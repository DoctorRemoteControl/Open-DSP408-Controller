package de.drremote.dsp408.cloud.core;

import de.drremote.dsp408.api.*;
import de.drremote.dsp408.cloud.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CloudHubTest {
    @TempDir Path directory;
    final UUID owner=UUID.randomUUID(), stranger=UUID.randomUUID(), id=UUID.randomUUID();
    final Bridge bridge=new Bridge(id,owner,UUID.randomUUID(),"Stage",UUID.randomUUID());
    final MutableClock clock=new MutableClock();
    DefaultCloudHub hub;
    @BeforeEach void start() throws Exception { hub=new DefaultCloudHub(directory.resolve("bridges.json"),clock);hub.register(bridge); }
    @AfterEach void stop() { if(hub!=null)hub.close(); }
    ControlStateDto state() { return new ControlStateDto("main","runtime-a",3,true,List.of(),new CapabilitiesDto("main",true,true,"test","fir408",List.of(),List.of(),null),SettingsCacheDto.empty()); }
    Session online() { var s=hub.open(id);hub.publish(id,new Publication(s.id(),1,List.of("main"),List.of(state()),List.of()));return s; }
    CommandRequest edit() { return new CommandRequest(UUID.randomUUID(),"main","\"runtime-a.3\"",new ParameterWriteRequestDto("out8","gain",-6,false)); }
    void error(int status,Runnable action) { assertEquals(status,assertThrows(CloudException.class,action::run).status()); }

    @Test void ownershipSurvivesRestartAndOtherAccountsCannotInspectOrCommand() throws Exception {
        assertEquals(List.of(bridge),hub.bridges(owner));assertEquals(List.of(),hub.bridges(stranger));
        error(404,()->hub.bridge(stranger,id));error(404,()->hub.devices(stranger,id));
        error(404,()->hub.submit(stranger,id,edit()));error(404,()->hub.remove(stranger,id));
        assertThrows(Exception.class,()->new DefaultCloudHub(directory.resolve("bridges.json"),clock));
        hub.close();hub=new DefaultCloudHub(directory.resolve("bridges.json"),clock);
        assertEquals(bridge,hub.bridge(owner,id));assertEquals(List.of(),hub.devices(owner,id));
    }
    @Test void corruptionFailsWithoutReplacingTheRegistry() throws Exception {
        hub.close();Path file=directory.resolve("bridges.json");Files.writeString(file,"broken evidence");
        assertThrows(Exception.class,()->new DefaultCloudHub(file,clock));assertEquals("broken evidence",Files.readString(file));
    }
    @Test void commandsNeedFreshPublicationAndAnAlreadyWaitingBridge() {
        error(503,()->hub.submit(owner,id,edit()));var s=online();
        error(503,()->hub.submit(owner,id,edit()));var poll=hub.poll(id,s.id());
        clock.now+=3001;error(503,()->hub.submit(owner,id,edit()));assertFalse(poll.isDone());
    }
    @Test void handoffIsConditionalAndIdempotentWithNoCommandQueue() {
        var s=online();var poll=hub.poll(id,s.id());var request=edit();
        var outcome=hub.submit(owner,id,request);var command=poll.join();
        assertEquals("PENDING",outcome.status());assertEquals(request.id(),command.id());
        assertEquals("\"runtime-a.3\"",command.expectedEtag());assertEquals(clock.millis()+2000,command.expiresAtEpochMs());
        assertEquals(outcome,hub.submit(owner,id,request));
        error(409,()->hub.submit(owner,id,new CommandRequest(request.id(),"main",request.expectedEtag(),new ParameterWriteRequestDto("out8","gain",-8,false))));
        error(503,()->hub.submit(owner,id,edit()));
        hub.reply(id,new Reply(s.id(),request.id(),"main",null,"revision_conflict",state()));
        assertEquals("REJECTED",hub.outcome(owner,id,request.id()).status());
        assertEquals("revision_conflict",hub.outcome(owner,id,request.id()).errorCode());
    }
    @Test void lostReplyBecomesUncertainAndBlocksNewWritesUntilLateReplyOrNewSession() {
        var s=online();var poll=hub.poll(id,s.id());var request=edit();hub.submit(owner,id,request);assertNotNull(poll.join());
        clock.now+=2001;hub.sweep();assertEquals("UNCERTAIN",hub.outcome(owner,id,request.id()).status());
        hub.publish(id,new Publication(s.id(),2,List.of("main"),List.of(),List.of()));
        var next=hub.poll(id,s.id());error(503,()->hub.submit(owner,id,edit()));
        hub.reply(id,new Reply(s.id(),request.id(),"main",null,"expired",null));
        assertEquals("REJECTED",hub.outcome(owner,id,request.id()).status());
        assertEquals("PENDING",hub.submit(owner,id,edit()).status());assertNotNull(next.join());
    }
    @Test void replacementFencesOldPollsPublicationsAndReplies() {
        var s=online();var poll=hub.poll(id,s.id());var replacement=hub.open(id);
        assertTrue(poll.isCompletedExceptionally());
        error(409,()->hub.publish(id,new Publication(s.id(),2,List.of("main"),List.of(state()),List.of())));
        error(409,()->hub.poll(id,s.id()));
        error(409,()->hub.reply(id,new Reply(s.id(),UUID.randomUUID(),"main",null,"expired",null)));
        assertNotEquals(s.id(),replacement.id());assertEquals(List.of(),hub.devices(owner,id));
    }
    @Test void publicationSequenceMembershipAndConditionalBaselineCannotRegress() {
        var s=online();error(409,()->hub.publish(id,new Publication(s.id(),1,List.of("main"),List.of(state()),List.of())));
        var poll=hub.poll(id,s.id());var r=edit();error(412,()->hub.submit(owner,id,new CommandRequest(r.id(),"main","\"runtime-a.2\"",r.request())));
        assertFalse(poll.isDone());hub.publish(id,new Publication(s.id(),2,List.of(),List.of(),List.of()));
        assertEquals(List.of(),hub.devices(owner,id));error(404,()->hub.submit(owner,id,r));
    }
    @Test void cancellationPollTimeoutAndRemovalReleaseAdmission() {
        var s=online();var first=hub.poll(id,s.id());error(409,()->hub.poll(id,s.id()));
        hub.cancelPoll(id,s.id(),first);assertTrue(first.isCancelled());
        var second=hub.poll(id,s.id());clock.now+=10001;hub.sweep();assertNull(second.join());
        var third=hub.poll(id,s.id());hub.remove(owner,id);assertTrue(third.isCompletedExceptionally());
        error(404,()->hub.binding(id));assertEquals(List.of(),hub.bridges(owner));
    }
    @Test void malformedPublicationIsAtomicAndDoesNotRemoveExistingDevices() {
        var s=online();error(422,()->hub.publish(id,new Publication(s.id(),2,List.of("bad id"),List.of(),List.of())));
        assertEquals("main",hub.devices(owner,id).getFirst().state().dspId());
    }
    @Test void commandNamesAreBoundedBeforeConsumingTheWaitingPoll() {
        var s=online();var poll=hub.poll(id,s.id());
        var bad=new CommandRequest(UUID.randomUUID(),"main","\"runtime-a.3\"",new ParameterWriteRequestDto("out8","g".repeat(1024),-6,false));
        error(422,()->hub.submit(owner,id,bad));assertFalse(poll.isDone());
    }
    @Test void fixedOutcomeCapacityDoesNotEvictUnexpiredRequestKeys() {
        var s=online();CommandRequest first=null;
        for(int i=0;i<512;i++){
            var poll=hub.poll(id,s.id());var edit=edit();if(first==null)first=edit;
            hub.submit(owner,id,edit);poll.join();hub.reply(id,new Reply(s.id(),edit.id(),"main",null,"expired",null));
        }
        var waiting=hub.poll(id,s.id());error(503,()->hub.submit(owner,id,edit()));assertFalse(waiting.isDone());
        assertEquals("REJECTED",hub.submit(owner,id,first).status());
        clock.now+=120001;hub.sweep();assertNull(waiting.join());
        hub.publish(id,new Publication(s.id(),2,List.of("main"),List.of(),List.of()));
        var fresh=hub.poll(id,s.id());hub.submit(owner,id,edit());assertNotNull(fresh.join());
    }
    @Test void bridgeCapacityIsPersistentAndCannotBeBypassedByRestart()throws Exception {
        for(int i=1;i<128;i++)hub.register(new Bridge(UUID.randomUUID(),owner,UUID.randomUUID(),"Stage"+i,UUID.randomUUID()));
        error(503,()->hub.register(new Bridge(UUID.randomUUID(),owner,UUID.randomUUID(),"Overflow",UUID.randomUUID())));
        hub.close();hub=new DefaultCloudHub(directory.resolve("bridges.json"),clock);assertEquals(128,hub.bridges(owner).size());
    }
    @Test void aliasesThatThePhysicalRuntimeCanonicalizesAreRejectedBeforeHandoff() {
        var s=online();var poll=hub.poll(id,s.id());
        for(String alias:List.of("OUT8","output8","11")) {
            assertEquals("Out8",de.drremote.dsp408controller.core.protocol.DspChannel.parse(alias).displayName());
            var request=new CommandRequest(UUID.randomUUID(),"main","\"runtime-a.3\"",new ParameterWriteRequestDto(alias,"gain",-8,false));
            error(422,()->hub.submit(owner,id,request));assertFalse(poll.isDone());
        }
        hub.submit(owner,id,edit());assertEquals("out8",poll.join().request().channelId());
    }
    @Test void individuallyValidDeltasCannotOverflowTheAccumulatedDeviceResponse()throws Exception {
        var s=online();String message="m".repeat(600_000);
        var cache=new SettingsCacheDto("READY",true,1,1,List.of(),1L,2L,1,message);
        var first=new ControlStateDto("main","runtime-a",4,true,List.of(),state().capabilities(),cache);
        var second=new ControlStateDto("second","runtime-b",1,true,List.of(),new CapabilitiesDto("second",true,true,"test","fir408",List.of(),List.of(),null),cache);
        hub.publish(id,new Publication(s.id(),2,List.of("main"),List.of(first),List.of()));
        error(413,()->hub.publish(id,new Publication(s.id(),3,List.of("main","second"),List.of(second),List.of())));
        assertEquals(1,hub.devices(owner,id).size());
        assertTrue(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(Map.of("devices",hub.devices(owner,id))).length<1_048_576);
        hub.publish(id,new Publication(s.id(),3,List.of("main"),List.of(),List.of()));
    }
    @Test void oversizedReplyCannotCreateAnUnboundedOutcomeResponse() {
        var s=online();var poll=hub.poll(id,s.id());var command=edit();hub.submit(owner,id,command);poll.join();
        var result=new ParameterWriteResultDto("wire","main","out8","gain",-6,-6,ParameterWriteStatus.ACKNOWLEDGED,true,true,null,null,"m".repeat(1_000_000),clock.millis());
        error(413,()->hub.reply(id,new Reply(s.id(),command.id(),"main",result,null,null)));
        assertEquals("PENDING",hub.outcome(owner,id,command.id()).status());
    }
    @Test void accumulatedOutcomesHaveAByteBudgetInAdditionToTheirCountLimit() {
        var s=online();String message="m".repeat(600_000);
        for(int i=0;i<27;i++){
            var poll=hub.poll(id,s.id());var command=edit();hub.submit(owner,id,command);poll.join();
            hub.reply(id,new Reply(s.id(),command.id(),"main",new ParameterWriteResultDto("wire","main","out8","gain",-6,-6,ParameterWriteStatus.ACKNOWLEDGED,true,true,null,null,message,clock.millis()),null,null));
        }
        var poll=hub.poll(id,s.id());var command=edit();hub.submit(owner,id,command);poll.join();
        error(503,()->hub.reply(id,new Reply(s.id(),command.id(),"main",new ParameterWriteResultDto("wire","main","out8","gain",-6,-6,ParameterWriteStatus.ACKNOWLEDGED,true,true,null,null,message,clock.millis()),null,null)));
        assertEquals("PENDING",hub.outcome(owner,id,command.id()).status());
    }
    static final class MutableClock extends Clock {
        long now=1_800_000_000_000L;
        public ZoneId getZone(){return ZoneOffset.UTC;} public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return Instant.ofEpochMilli(now);} public long millis(){return now;}
    }
}
