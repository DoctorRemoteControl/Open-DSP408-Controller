package de.drremote.dsp408.cloud.core;

import de.drremote.dsp408.api.*;
import de.drremote.dsp408.cloud.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

/** Single-process hosted coordination. Physical I/O always remains at the bridge. */
public final class DefaultCloudHub implements CloudHub,AutoCloseable {
    private final BridgeRegistry registry;
    private final Clock clock;
    private final ScheduledExecutorService timer;
    private final Map<UUID,Bridge> bridges;
    private final Map<UUID,Link> links=new HashMap<>();
    private final Map<Key,Entry> outcomes=new LinkedHashMap<>();
    private boolean closed;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON=new com.fasterxml.jackson.databind.ObjectMapper();
    // Reserve 64KiB below the transport limit for envelopes and freshness changes.
    private static int responseBudget(Object value){
        int[] bytes={0};
        try{JSON.writeValue(new java.io.OutputStream(){
            private void add(int count)throws IOException {if(count>983_040-bytes[0])throw new IOException("Response budget exceeded");bytes[0]+=count;}
            @Override public void write(int value)throws IOException {add(1);}
            @Override public void write(byte[] value,int offset,int count)throws IOException {add(count);}
        },value);}catch(IOException failure){throw error(413,"state_too_large","Retained state or outcome exceeds response budget");}
        return bytes[0];
    }
    private record Key(UUID bridge,UUID command) { }
    private static final class Entry {
        final CommandRequest request;final long created;
        Outcome outcome;
        int retainedBytes=256;
        Entry(CommandRequest request,long now){this.request=request;created=now;outcome=new Outcome(request.id(),"PENDING",null,null,null);}
    }
    private static final class Link {
        final UUID session=UUID.randomUUID();
        long sequence,lastPublication,pollDeadline,commandDeadline;
        final Map<String,ControlStateDto> states=new LinkedHashMap<>();
        final Map<String,MeterStateDto> meters=new HashMap<>();
        CompletableFuture<Command> poll;
        Entry inFlight;
    }
    public DefaultCloudHub(Path file,Clock clock)throws IOException {
        this.clock=Objects.requireNonNull(clock);registry=new BridgeRegistry(file);bridges=new LinkedHashMap<>(registry.snapshot());
        timer=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"dsp408-cloud-expiry");t.setDaemon(true);return t;});
        timer.scheduleWithFixedDelay(this::sweep,100,100,TimeUnit.MILLISECONDS);
    }
    private static CloudException error(int status,String code,String message){return new CloudException(status,code,message);}
    private void active(){if(closed)throw error(503,"unavailable","Cloud backend stopped");}
    @Override public synchronized Bridge binding(UUID id){active();Bridge bridge=bridges.get(id);if(bridge==null)throw error(404,"not_found","Bridge not found");return bridge;}
    @Override public synchronized Bridge bridge(UUID owner,UUID id){Bridge bridge=binding(id);if(!bridge.ownerId().equals(owner))throw error(404,"not_found","Bridge not found");return bridge;}
    @Override public synchronized List<Bridge> bridges(UUID owner){active();return bridges.values().stream().filter(b->b.ownerId().equals(owner)).toList();}
    @Override public synchronized void register(Bridge bridge){
        active();BridgeRegistry.validate(bridge);
        if(bridges.size()>=128)throw error(503,"capacity","Bridge capacity reached");
        if(bridges.containsKey(bridge.id())||bridges.values().stream().anyMatch(b->b.credentialId().equals(bridge.credentialId())||b.installId().equals(bridge.installId())))throw error(409,"conflict","Bridge identity already exists");
        Map<UUID,Bridge> replacement=new LinkedHashMap<>(bridges);replacement.put(bridge.id(),bridge);persist(replacement);
    }
    private void persist(Map<UUID,Bridge> replacement){
        try{registry.replace(replacement);}catch(IOException failure){throw error(503,"storage_unavailable","Bridge registry update failed");}
        bridges.clear();bridges.putAll(replacement);
    }
    @Override public void remove(UUID owner,UUID id){
        CompletableFuture<Command> poll;
        synchronized(this){bridge(owner,id);Map<UUID,Bridge> replacement=new LinkedHashMap<>(bridges);replacement.remove(id);persist(replacement);poll=retire(links.remove(id));}
        if(poll!=null)poll.completeExceptionally(error(409,"session_changed","Bridge removed"));
    }
    private Link session(UUID id,UUID session){binding(id);Link link=links.get(id);if(link==null||!link.session.equals(session))throw error(409,"session_changed","Open a current bridge session");return link;}
    private CompletableFuture<Command> retire(Link link){
        if(link==null)return null;
        if(link.inFlight!=null)link.inFlight.outcome=new Outcome(link.inFlight.request.id(),"UNCERTAIN",null,"session_changed",null);
        return link.poll;
    }
    @Override public Session open(UUID id){
        CompletableFuture<Command> previous;Session result;
        synchronized(this){binding(id);previous=retire(links.get(id));Link link=new Link();links.put(id,link);result=new Session(link.session,clock.millis());}
        if(previous!=null)previous.completeExceptionally(error(409,"session_changed","Bridge session replaced"));return result;
    }
    private static boolean validId(String id){return id!=null&&id.matches("[a-z0-9][a-z0-9_-]{0,63}");}
    @Override public synchronized void publish(UUID id,Publication publication){
        Link link=session(id,publication.sessionId());
        if(publication.sequence()<=link.sequence)throw error(409,"stale_publication","Publication sequence must increase");
        Set<String> members=new HashSet<>(publication.deviceIds());
        if(members.size()!=publication.deviceIds().size()||members.size()>32||members.stream().anyMatch(d->!validId(d))||publication.states().size()>32||publication.meters().size()>32)throw error(422,"invalid_publication","Invalid device membership or publication capacity");
        Map<String,ControlStateDto> states=new LinkedHashMap<>(link.states);states.keySet().retainAll(members);
        Set<String> updated=new HashSet<>();
        for(var state:publication.states()) {
            if(state==null||!members.contains(state.dspId())||!updated.add(state.dspId())||state.instanceId().isBlank()||state.instanceId().length()>128||state.revision()<0||state.channels().size()>32||state.capabilities()==null||state.settingsCache()==null)throw error(422,"invalid_publication","Incomplete control state");
            ControlStateDto old=states.get(state.dspId());
            if(old!=null&&old.instanceId().equals(state.instanceId())&&old.revision()>state.revision())throw error(409,"stale_publication","Control revision regressed");
            states.put(state.dspId(),state);
        }
        if(!states.keySet().containsAll(members))throw error(422,"invalid_publication","New devices require a control state");
        Map<String,MeterStateDto> meters=new HashMap<>(link.meters);meters.keySet().retainAll(members);updated.clear();
        for(var meter:publication.meters()) {
            if(meter==null||!members.contains(meter.dspId())||!updated.add(meter.dspId())||meter.meters()==null||meter.meters().channels().size()>32)throw error(422,"invalid_publication","Invalid meter update");
            meters.put(meter.dspId(),meter.meters());
        }
        long observed=clock.millis();
        responseBudget(Map.of("devices",states.values().stream().map(s->new RemoteDevice(id,s,meters.get(s.dspId()),observed,true)).toList()));
        link.states.clear();link.states.putAll(states);link.meters.clear();link.meters.putAll(meters);link.sequence=publication.sequence();link.lastPublication=observed;
    }
    @Override public synchronized List<RemoteDevice> devices(UUID owner,UUID id){
        bridge(owner,id);Link link=links.get(id);if(link==null)return List.of();
        boolean online=clock.millis()-link.lastPublication<=3000;
        return link.states.values().stream().map(s->new RemoteDevice(id,s,link.meters.get(s.dspId()),link.lastPublication,online)).toList();
    }
    @Override public synchronized CompletableFuture<Command> poll(UUID id,UUID sessionId){
        Link link=session(id,sessionId);if(link.poll!=null)throw error(409,"poll_busy","One bridge poll is already active");
        link.poll=new CompletableFuture<>();link.pollDeadline=clock.millis()+10_000;return link.poll;
    }
    @Override public void cancelPoll(UUID id,UUID sessionId,CompletableFuture<Command> poll){
        synchronized(this){Link link=links.get(id);if(link==null||!link.session.equals(sessionId)||link.poll!=poll)return;link.poll=null;}
        poll.cancel(false);
    }
    @Override public Outcome submit(UUID owner,UUID id,CommandRequest request){
        CompletableFuture<Command> waiting;Command command;Outcome result;
        synchronized(this){
            bridge(owner,id);
            if(request==null||request.id()==null||!validId(request.dspId())||request.expectedEtag()==null||request.expectedEtag().length()>256||request.request()==null)throw error(422,"invalid_command","Command ID, device, condition and request are required");
            if(!request.request().channelId().matches("(?:in[a-d]|out[1-8])")||!request.request().parameter().matches("(?:gain|mute|phase|delay)"))throw error(422,"invalid_command","Use canonical channel and parameter identifiers");
            Key key=new Key(id,request.id());Entry previous=outcomes.get(key);
            if(previous!=null){if(!previous.request.equals(request))throw error(409,"request_conflict","Command ID already has different content");return previous.outcome;}
            Link link=links.get(id);
            if(link==null||clock.millis()-link.lastPublication>3000||link.poll==null||link.poll.isDone()||link.pollDeadline<=clock.millis()||link.inFlight!=null)throw error(503,"bridge_busy_or_offline","Bridge is offline or busy; command not sent");
            var state=link.states.get(request.dspId());if(state==null)throw error(404,"not_found","Device not published by bridge");
            if(!state.connected())throw error(503,"device_offline","DSP is disconnected; command not sent");
            if(!state.etag().equals(request.expectedEtag()))throw error(412,"revision_conflict","Device state changed; command not sent");
            prune();if(outcomes.size()>=512)throw error(503,"capacity","Command outcome capacity reached; command not sent");
            Entry entry=new Entry(request,clock.millis());outcomes.put(key,entry);link.inFlight=entry;link.commandDeadline=clock.millis()+2000;
            waiting=link.poll;link.poll=null;command=new Command(link.session,request.id(),request.dspId(),request.expectedEtag(),link.commandDeadline,request.request());result=entry.outcome;
        }
        if(!waiting.complete(command)) {
            synchronized(this){Entry entry=outcomes.get(new Key(id,request.id()));if(entry!=null)entry.outcome=new Outcome(request.id(),"UNCERTAIN",null,"delivery_unknown",null);}
        }
        return result;
    }
    @Override public synchronized Outcome outcome(UUID owner,UUID bridge,UUID command){
        bridge(owner,bridge);Entry entry=outcomes.get(new Key(bridge,command));if(entry==null)throw error(404,"not_found","Command outcome not found");return entry.outcome;
    }
    @Override public synchronized void reply(UUID id,Reply reply){
        Link link=session(id,reply.sessionId());Entry entry=outcomes.get(new Key(id,reply.commandId()));
        if(entry==null||link.inFlight!=entry||!entry.request.dspId().equals(reply.dspId()))throw error(409,"reply_conflict","Reply does not match the active command");
        Outcome next;
        if(reply.result()!=null) {
            var result=reply.result();var request=entry.request.request();
            if(reply.errorCode()!=null||!reply.dspId().equals(result.dspId())||!request.channelId().equals(result.channelId())||!request.parameter().equals(result.parameter()))throw error(422,"invalid_reply","Reply target does not match command");
            next=new Outcome(reply.commandId(),result.status()==ParameterWriteStatus.UNCERTAIN?"UNCERTAIN":"COMPLETED",result,null,null);
        } else {
            if(!Set.of("expired","revision_conflict","unavailable","uncertain").contains(Objects.toString(reply.errorCode(),"")))throw error(422,"invalid_reply","Unknown reply outcome");
            if(reply.current()!=null&&!reply.dspId().equals(reply.current().dspId()))throw error(422,"invalid_reply","Conflict state belongs to another target");
            next=new Outcome(reply.commandId(),"uncertain".equals(reply.errorCode())?"UNCERTAIN":"REJECTED",null,reply.errorCode(),reply.current());
        }
        int bytes=responseBudget(next);
        if(outcomes.values().stream().mapToInt(e->e.retainedBytes).sum()-entry.retainedBytes+bytes>16_777_216)throw error(503,"capacity","Command outcome byte capacity reached");
        entry.outcome=next;entry.retainedBytes=bytes;link.inFlight=null;
    }
    private void prune(){
        long cutoff=clock.millis()-120_000;
        outcomes.entrySet().removeIf(e->e.getValue().created<cutoff&&links.values().stream().noneMatch(l->l.inFlight==e.getValue()));
    }
    void sweep(){
        List<CompletableFuture<Command>> expired=new ArrayList<>();
        synchronized(this){if(closed)return;long now=clock.millis();for(Link link:links.values()){
            if(link.poll!=null&&link.pollDeadline<=now){expired.add(link.poll);link.poll=null;}
            if(link.inFlight!=null&&link.commandDeadline<=now&&"PENDING".equals(link.inFlight.outcome.status()))link.inFlight.outcome=new Outcome(link.inFlight.request.id(),"UNCERTAIN",null,"reply_timeout",null);
        }prune();}
        expired.forEach(p->p.complete(null));
    }
    @Override public void close(){
        List<CompletableFuture<Command>> polls;
        synchronized(this){if(closed)return;closed=true;polls=links.values().stream().map(this::retire).filter(Objects::nonNull).toList();links.clear();}
        timer.shutdownNow();polls.forEach(p->p.completeExceptionally(error(503,"unavailable","Cloud backend stopped")));registry.close();
    }
}
