package de.drremote.dsp408.cloud.api;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import de.drremote.dsp408.cloud.api.CloudModels.*;
/** Owner-scoped application operations; machine calls require BridgeCredentials at the adapter. */
public interface CloudHub {
    void register(Bridge bridge);
    List<Bridge> bridges(UUID owner);
    Bridge bridge(UUID owner, UUID bridgeId);
    Bridge binding(UUID bridgeId);
    void remove(UUID owner, UUID bridgeId);
    List<RemoteDevice> devices(UUID owner, UUID bridgeId);
    Session open(UUID bridgeId);
    void publish(UUID bridgeId, Publication publication);
    CompletableFuture<Command> poll(UUID bridgeId, UUID sessionId);
    void cancelPoll(UUID bridgeId, UUID sessionId, CompletableFuture<Command> poll);
    void reply(UUID bridgeId, Reply reply);
    Outcome submit(UUID owner, UUID bridgeId, CommandRequest request);
    Outcome outcome(UUID owner, UUID bridgeId, UUID commandId);
}
