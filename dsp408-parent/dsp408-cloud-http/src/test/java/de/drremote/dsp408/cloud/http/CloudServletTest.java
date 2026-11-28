package de.drremote.dsp408.cloud.http;

import com.fasterxml.jackson.databind.*;
import de.drremote.dsp408.cloud.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.*;
import de.drremote.dsp408.cloud.core.DefaultCloudHub;
import de.drremote.dsp408.cloud.bridge.OutgoingBridge;
import de.drremote.dsp408.api.*;
import org.eclipse.jetty.server.*;
import org.eclipse.jetty.servlet.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CloudServletTest {
    @TempDir Path directory;
    final UUID owner=UUID.randomUUID(),other=UUID.randomUUID();
    final ObjectMapper json=new ObjectMapper();
    DefaultCloudHub hub;
    Server server;
    URI base;
    final Credentials credentials=new Credentials();
    HttpClient client;
    final java.util.concurrent.CountDownLatch registered=new java.util.concurrent.CountDownLatch(1);
    final java.util.concurrent.atomic.AtomicBoolean failNextReply=new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.CountDownLatch failedReply=new java.util.concurrent.CountDownLatch(1);
    @BeforeEach void start()throws Exception {
        hub=new DefaultCloudHub(directory.resolve("registry.json"),Clock.systemUTC());
        server=new Server(new InetSocketAddress("127.0.0.1",0));
        var context=new ServletContextHandler();context.setContextPath("/");server.setHandler(context);
        context.addFilter(new FilterHolder((javax.servlet.Filter)(request,response,chain)->{
            if(((javax.servlet.http.HttpServletRequest)request).getRequestURI().endsWith("/reply")&&failNextReply.compareAndSet(true,false)){
                ((javax.servlet.http.HttpServletResponse)response).setStatus(503);failedReply.countDown();return;
            }
            chain.doFilter(request,response);
        }),"/*",EnumSet.of(javax.servlet.DispatcherType.REQUEST));
        CloudHub observed=(CloudHub)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{CloudHub.class},(proxy,method,args)->{
            try{Object result=method.invoke(hub,args);if(method.getName().equals("poll"))registered.countDown();return result;}
            catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
        });
        var holder=new ServletHolder(new CloudServlet(observed,token->{if("owner".equals(token))return owner;if("other".equals(token))return other;throw new CloudException(401,"unauthorized","Authentication required");},credentials));
        holder.setAsyncSupported(true);context.addServlet(holder,"/api/cloud/v1/*");server.start();
        base=URI.create("http://127.0.0.1:"+((ServerConnector)server.getConnectors()[0]).getLocalPort()+"/api/cloud/v1");
        client=HttpClient.newHttpClient();
    }
    @AfterEach void stop()throws Exception {if(client!=null)client.shutdownNow();if(hub!=null)hub.close();if(server!=null)server.stop();}
    HttpResponse<String> call(String method,String path,String token,Object body)throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(3));
        if(token!=null)request.header("Authorization","Bearer "+token);
        if(body!=null)request.header("Content-Type","application/json");
        return client.send(request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body instanceof String s?s:json.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    Enrollment enroll()throws Exception {var response=call("POST","/bridges","owner",Map.of("name","Stage"));assertEquals(201,response.statusCode(),response.body());return json.readValue(response.body(),Enrollment.class);}
    @Test void everyAccountRouteRequiresVerifiedIdentityAndDoesNotTrustOwnerHeaders()throws Exception {
        assertEquals(401,call("GET","/bridges",null,null).statusCode());
        assertEquals(401,call("POST","/bridges","garbage",Map.of("name","Stage")).statusCode());
        var e=enroll();assertEquals(owner,e.bridge().ownerId());
        assertEquals(404,call("GET","/bridges/"+e.bridge().id()+"/devices","other",null).statusCode());
        assertEquals(404,call("DELETE","/bridges/"+e.bridge().id(),"other",null).statusCode());
        assertTrue(hub.bridges(owner).contains(e.bridge()));
    }
    @Test void credentialIsReturnedOnceAndRevokedWithOwnedBridge()throws Exception {
        var e=enroll();assertNotNull(e.token());var response=call("GET","/bridges","owner",null);
        assertFalse(response.body().contains(e.token()));assertTrue(response.body().contains("Stage"));
        assertEquals(204,call("DELETE","/bridges/"+e.bridge().id(),"owner",null).statusCode());
        assertEquals(e.bridge().credentialId(),credentials.revoked);
        assertEquals(List.of(),hub.bridges(owner));
    }
    @Test void machineSessionRequiresBoundCredentialAndInstallIdentity()throws Exception {
        var e=enroll();String path="/bridges/"+e.bridge().id()+"/session";
        assertEquals(401,call("POST",path,"owner",Map.of("installId",e.bridge().installId())).statusCode());
        assertEquals(409,call("POST",path,e.token(),Map.of("installId",UUID.randomUUID())).statusCode());
        var response=call("POST",path,e.token(),Map.of("installId",e.bridge().installId()));assertEquals(200,response.statusCode(),response.body());
        Session session=json.readValue(response.body(),Session.class);assertNotNull(session.id());
        assertEquals(204,call("POST","/bridges/"+e.bridge().id()+"/publish",e.token(),new Publication(session.id(),1,List.of(),List.of(),List.of())).statusCode());
    }
    @Test void missingInvalidAndOversizedBodiesHaveBoundedErrors()throws Exception {
        assertEquals(422,call("POST","/bridges","owner","null").statusCode());
        assertEquals(422,call("POST","/bridges","owner","{broken").statusCode());
        assertEquals(413,call("POST","/bridges","owner","x".repeat(1_048_577)).statusCode());
        assertEquals(422,call("POST","/bridges","owner",Map.of("name","Stage","ownerId",other)).statusCode());
        assertEquals(List.of(),hub.bridges(owner));
    }
    @Test void ambiguousTrailingJsonCannotIssueAnEnrollment()throws Exception {
        assertEquals(422,call("POST","/bridges","owner","{\"name\":\"A\"} {\"name\":\"B\"}").statusCode());
        assertEquals(List.of(),hub.bridges(owner));assertTrue(credentials.tokens.isEmpty());
    }
    @Test void failedRegistryWriteRevokesIssuedCredentialWithoutClaimingEnrollment()throws Exception {
        Files.createDirectory(directory.resolve("registry.json"));Files.writeString(directory.resolve("registry.json/keep"),"evidence");
        var response=call("POST","/bridges","owner",Map.of("name","Stage"));
        assertEquals(503,response.statusCode(),response.body());assertTrue(credentials.tokens.isEmpty());
        assertNotNull(credentials.revoked);assertEquals(List.of(),hub.bridges(owner));
        assertEquals("evidence",Files.readString(directory.resolve("registry.json/keep")));
    }
    @Test void asynchronousPollIsFencedAndCompletedWhenSessionChanges()throws Exception {
        var e=enroll();Session s=hub.open(e.bridge().id());
        var request=HttpRequest.newBuilder(URI.create(base+"/bridges/"+e.bridge().id()+"/next?sessionId="+s.id())).header("Authorization","Bearer "+e.token()).GET().timeout(Duration.ofSeconds(3)).build();
        var polling=client.sendAsync(request,HttpResponse.BodyHandlers.ofString());
        assertTrue(registered.await(2,java.util.concurrent.TimeUnit.SECONDS));assertFalse(polling.isDone());
        hub.open(e.bridge().id());var result=polling.get(3,java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(409,result.statusCode(),result.body());
    }
    @Test void realOutgoingBridgeAndHttpBackendDeliverOneConditionalWriteWithoutImplicitDeviceIo()throws Exception {endToEnd(false);}
    @Test void failedReplyRecoveryRefreshesSessionAndAllowsExplicitlyRefreshedNextCommand()throws Exception {endToEnd(true);}
    void endToEnd(boolean recoverLostReply)throws Exception {
        var state=new java.util.concurrent.atomic.AtomicReference<>(new ControlStateDto("main","runtime-local",3,true,List.of(),
                new CapabilitiesDto("main",true,true,"test","fir408",List.of(),List.of(),null),new SettingsCacheDto("READY",true,1,1,List.of(),1L,101L,1,"Ready")));
        var writes=new java.util.concurrent.atomic.AtomicInteger();
        var forbidden=new java.util.concurrent.atomic.AtomicReference<String>();
        DspService[] service=new DspService[1];
        service[0]=(DspService)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{DspService.class},(proxy,method,args)->switch(method.getName()){
            case "getDeviceRegistry"->new DspDeviceRegistryDto("managed",true,List.of(new DspDeviceDefinitionDto("main","127.0.0.1",9761,"fir408",false)));
            case "forDsp"->{assertEquals("main",args[0]);yield service[0];}
            case "getControlState"->state.get();
            case "getMeters"->new MeterStateDto(List.of(),null,false,null);
            case "writeParameterConditional"->{
                ParameterWriteRequestDto request=(ParameterWriteRequestDto)args[0];
                assertEquals(writes.get()==0?"\"runtime-local.3\"":"\"runtime-local.5\"",args[1]);assertEquals(true,args[2]);
                writes.incrementAndGet();state.set(new ControlStateDto("main","runtime-local",state.get().revision()+1,true,List.of(),state.get().capabilities(),state.get().settingsCache()));
                yield new ParameterWriteResultDto("wire-result","main",request.channelId(),request.parameter(),request.value(),request.value(),ParameterWriteStatus.ACKNOWLEDGED,true,true,null,null,"ACK only",System.currentTimeMillis());
            }
            default->{forbidden.set(method.getName());throw new AssertionError("Unexpected device I/O: "+method.getName());}
        });
        Enrollment e=enroll();String path="/bridges/"+e.bridge().id();
        try(OutgoingBridge bridge=new OutgoingBridge(service[0],base,e.bridge().id(),e.bridge().installId(),e.token())){
            bridge.start();assertTrue(registered.await(3,java.util.concurrent.TimeUnit.SECONDS));
            long deadline=System.nanoTime()+3_000_000_000L;
            while(hub.devices(owner,e.bridge().id()).isEmpty()){assertTrue(System.nanoTime()<deadline,"No bridge publication");Thread.sleep(10);}
            assertEquals(0,writes.get());assertNull(forbidden.get());
            var command=new CommandRequest(UUID.randomUUID(),"main","\"runtime-local.3\"",new ParameterWriteRequestDto("out8","gain",-8,false));
            failNextReply.set(recoverLostReply);
            var submitted=call("POST",path+"/commands","owner",command);assertEquals(202,submitted.statusCode(),submitted.body());
            if(recoverLostReply){
                assertTrue(failedReply.await(3,java.util.concurrent.TimeUnit.SECONDS));deadline=System.nanoTime()+3_000_000_000L;
                while(!"session_changed".equals(hub.outcome(owner,e.bridge().id(),command.id()).errorCode())){assertTrue(System.nanoTime()<deadline,"Failed reply did not retire its blocked session");Thread.sleep(10);}
                state.set(new ControlStateDto("main","runtime-local",5,true,List.of(),state.get().capabilities(),new SettingsCacheDto("READY",true,1,1,List.of(),200L,500L,2,"Explicit refresh")));
                deadline=System.nanoTime()+3_000_000_000L;
                while(hub.devices(owner,e.bridge().id()).isEmpty()||hub.devices(owner,e.bridge().id()).getFirst().state().revision()!=5){assertTrue(System.nanoTime()<deadline,"Refresh was not republished");Thread.sleep(10);}
                command=new CommandRequest(UUID.randomUUID(),"main","\"runtime-local.5\"",new ParameterWriteRequestDto("out8","gain",-8,false));
                var next=call("POST",path+"/commands","owner",command);assertEquals(202,next.statusCode(),next.body());
            }
            Outcome outcome;deadline=System.nanoTime()+3_000_000_000L;
            do{outcome=json.readValue(call("GET",path+"/commands/"+command.id(),"owner",null).body(),Outcome.class);if(!outcome.status().equals("PENDING"))break;assertTrue(System.nanoTime()<deadline,"No bridge reply");Thread.sleep(10);}while(true);
            assertEquals("COMPLETED",outcome.status());assertEquals(ParameterWriteStatus.ACKNOWLEDGED,outcome.result().status());assertEquals(recoverLostReply?2:1,writes.get());
            var replay=call("POST",path+"/commands","owner",command);assertEquals(202,replay.statusCode());assertEquals(outcome,json.readValue(replay.body(),Outcome.class));assertEquals(recoverLostReply?2:1,writes.get());
            assertEquals(409,call("POST",path+"/commands","owner",new CommandRequest(command.id(),"main",command.expectedEtag(),new ParameterWriteRequestDto("out8","gain",-9,false))).statusCode());
            assertEquals(404,call("GET",path+"/commands/"+command.id(),"other",null).statusCode());assertNull(forbidden.get());
        }
    }
    static final class Credentials implements BridgeCredentials {
        final Map<UUID,String> tokens=new HashMap<>();UUID revoked;
        public Credential issue(UUID bridge,UUID install,UUID owner,String label){UUID id=UUID.randomUUID();String token=UUID.randomUUID().toString();tokens.put(id,token);return new Credential(id,token);}
        public void validate(String token,Bridge bridge){if(!Objects.equals(tokens.get(bridge.credentialId()),token))throw new CloudException(401,"unauthorized","Machine credential required");}
        public void revoke(UUID id){tokens.remove(id);revoked=id;}
    }
}
