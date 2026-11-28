package de.drremote.dsp408.cloud.core;

import de.drremote.dsp408.cloud.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.*;
import org.osgi.service.component.annotations.*;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;

@Component(service=CloudHub.class,configurationPid="de.drremote.dsp408.cloud",configurationPolicy=ConfigurationPolicy.REQUIRE)
public final class CloudHubComponent implements CloudHub {
    private DefaultCloudHub hub;
    @Activate void activate(Map<String,Object> settings)throws Exception {
        Object value=settings.get("registry.file");
        if(!(value instanceof String path)||path.isBlank()||!Path.of(path).isAbsolute())throw new IllegalArgumentException("An absolute registry.file is required");
        hub=new DefaultCloudHub(Path.of(path),Clock.systemUTC());
    }
    @Deactivate void deactivate(){if(hub!=null)hub.close();}
    public void register(Bridge bridge){hub.register(bridge);}
    public List<Bridge> bridges(UUID owner){return hub.bridges(owner);}
    public Bridge bridge(UUID owner,UUID id){return hub.bridge(owner,id);}
    public Bridge binding(UUID id){return hub.binding(id);}
    public void remove(UUID owner,UUID id){hub.remove(owner,id);}
    public List<RemoteDevice> devices(UUID owner,UUID id){return hub.devices(owner,id);}
    public Session open(UUID id){return hub.open(id);}
    public void publish(UUID id,Publication value){hub.publish(id,value);}
    public CompletableFuture<Command> poll(UUID id,UUID session){return hub.poll(id,session);}
    public void cancelPoll(UUID id,UUID session,CompletableFuture<Command> poll){hub.cancelPoll(id,session,poll);}
    public void reply(UUID id,Reply reply){hub.reply(id,reply);}
    public Outcome submit(UUID owner,UUID id,CommandRequest request){return hub.submit(owner,id,request);}
    public Outcome outcome(UUID owner,UUID id,UUID command){return hub.outcome(owner,id,command);}
}
