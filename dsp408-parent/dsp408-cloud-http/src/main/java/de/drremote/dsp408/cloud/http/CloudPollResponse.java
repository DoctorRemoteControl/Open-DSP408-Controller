package de.drremote.dsp408.cloud.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.drremote.dsp408.cloud.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.Command;
import javax.servlet.*;
import javax.servlet.http.*;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** A pending poll consumes no servlet worker until its bounded response is ready. */
final class CloudPollResponse implements AsyncListener {
    private final AsyncContext context;
    private final CloudHub hub;
    private final UUID bridge,session;
    private final ObjectMapper json;
    private final AtomicBoolean finished=new AtomicBoolean();
    private volatile CompletableFuture<Command> poll;
    private CloudPollResponse(AsyncContext context,CloudHub hub,UUID bridge,UUID session,ObjectMapper json){this.context=context;this.hub=hub;this.bridge=bridge;this.session=session;this.json=json;}
    static void start(HttpServletRequest request,HttpServletResponse response,CloudHub hub,UUID bridge,UUID session,ObjectMapper json)throws IOException {
        if(!request.isAsyncSupported())throw new CloudException(503,"unavailable","Asynchronous bridge polling unavailable");
        AsyncContext context=request.startAsync();CloudPollResponse delivery=new CloudPollResponse(context,hub,bridge,session,json);
        context.setTimeout(12_000);context.addListener(delivery);
        try {
            delivery.poll=hub.poll(bridge,session);
            if(delivery.finished.get()){hub.cancelPoll(bridge,session,delivery.poll);return;}
            delivery.poll.whenComplete(delivery::ready);
        }catch(RuntimeException failure){delivery.ready(null,failure);}
    }
    private void ready(Command command,Throwable error){
        if(finished.get())return;
        try{context.start(()->{
            if(!finished.compareAndSet(false,true))return;
            try{
                HttpServletResponse response=(HttpServletResponse)context.getResponse();
                if(error!=null){Throwable cause=error instanceof CompletionException?error.getCause():error;
                    CloudServlet.failure(response,cause instanceof CloudException known?known:new CloudException(503,"unavailable","Bridge poll closed"),json);
                }else if(command==null)response.setStatus(204);
                else{response.setStatus(200);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");json.writeValue(response.getOutputStream(),command);}
            }catch(IOException|RuntimeException ignored){}finally{context.complete();}
        });}catch(RuntimeException closed){cancel();}
    }
    private void cancel(){
        if(!finished.compareAndSet(false,true))return;
        var current=poll;if(current!=null)hub.cancelPoll(bridge,session,current);
        try{context.complete();}catch(RuntimeException ignored){}
    }
    @Override public void onComplete(AsyncEvent event){cancel();}
    @Override public void onTimeout(AsyncEvent event){cancel();}
    @Override public void onError(AsyncEvent event){cancel();}
    @Override public void onStartAsync(AsyncEvent event){ }
}
