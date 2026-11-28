package de.drremote.dsp408.cloud.http;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import de.drremote.dsp408.cloud.api.*;
import de.drremote.dsp408.cloud.api.CloudModels.*;
import org.osgi.service.component.annotations.*;
import javax.servlet.*;
import javax.servlet.http.*;
import java.io.IOException;
import java.util.*;

/** Optional account/machine HTTP adapter; there is no anonymous control profile. */
@Component(service=Servlet.class,property={"osgi.http.whiteboard.servlet.pattern=/api/cloud/v1/*",
        "osgi.http.whiteboard.servlet.name=dsp408-cloud","osgi.http.whiteboard.servlet.asyncSupported:Boolean=true"})
public final class CloudServlet extends HttpServlet {
    @Reference private CloudHub hub;
    @Reference private CloudAccess access;
    @Reference private BridgeCredentials credentials;
    private final ObjectMapper json=JsonMapper.builder().disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).build();
    public CloudServlet(){ }
    public CloudServlet(CloudHub hub,CloudAccess access,BridgeCredentials credentials){this.hub=hub;this.access=access;this.credentials=credentials;}
    private record Create(String name) { }
    private record Open(UUID installId) { }

    @Override protected void service(HttpServletRequest request,HttpServletResponse response)throws IOException {
        response.setHeader("Cache-Control","no-store");response.setHeader("X-Content-Type-Options","nosniff");
        try {
            String raw=request.getPathInfo();String[] parts=raw==null?new String[0]:raw.substring(1).split("/",-1);
            String method=request.getMethod();
            if(parts.length==0||!parts[0].equals("bridges"))throw new CloudException(404,"not_found","Route not found");
            String token=bearer(request);
            if(parts.length==1){
                UUID owner=account(token);
                if(method.equals("GET")){write(response,200,Map.of("bridges",hub.bridges(owner)));return;}
                if(method.equals("POST")){enroll(owner,read(request,Create.class),response);return;}
                throw new CloudException(405,"method_not_allowed","Method not supported");
            }
            UUID id=uuid(parts[1]);String operation=parts.length>2?parts[2]:"";
            if(parts.length==3&&Set.of("session","publish","next","reply").contains(operation)){
                Bridge bridge=hub.binding(id);credentials.validate(token,bridge);
                switch(method+" "+operation){
                    case "POST session"->{Open body=read(request,Open.class);if(!bridge.installId().equals(body.installId()))throw new CloudException(409,"installation_conflict","Installation does not match bridge");write(response,200,hub.open(id));}
                    case "POST publish"->{hub.publish(id,read(request,Publication.class));response.setStatus(204);}
                    case "POST reply"->{hub.reply(id,read(request,Reply.class));response.setStatus(204);}
                    case "GET next"->{
                        String[] values=request.getParameterValues("sessionId");
                        if(values==null||values.length!=1)throw new CloudException(422,"invalid_session","Exactly one sessionId is required");
                        CloudPollResponse.start(request,response,hub,id,uuid(values[0]),json);
                    }
                    default->throw new CloudException(405,"method_not_allowed","Method not supported");
                }
                return;
            }
            UUID owner=account(token);Bridge bridge=hub.bridge(owner,id);
            if(parts.length==2&&method.equals("DELETE")){credentials.revoke(bridge.credentialId());hub.remove(owner,id);response.setStatus(204);return;}
            if(parts.length==3&&operation.equals("devices")&&method.equals("GET")){write(response,200,Map.of("devices",hub.devices(owner,id)));return;}
            if(parts.length==3&&operation.equals("commands")&&method.equals("POST")){
                JsonNode body=tree(request);
                if(!body.path("request").has("verify")||!body.path("request").path("verify").isBoolean())throw new CloudException(422,"invalid_command","Verification must be explicitly true or false");
                write(response,202,hub.submit(owner,id,json.treeToValue(body,CommandRequest.class)));return;
            }
            if(parts.length==4&&operation.equals("commands")&&method.equals("GET")){write(response,200,hub.outcome(owner,id,uuid(parts[3])));return;}
            throw new CloudException(404,"not_found","Route not found");
        }catch(CloudException failure){failure(response,failure,json);}
        catch(com.fasterxml.jackson.core.JacksonException|IllegalArgumentException|NullPointerException failure){failure(response,new CloudException(422,"invalid_request","Invalid JSON request or identifier"),json);}
        catch(RuntimeException failure){failure(response,new CloudException(503,"unavailable","Cloud backend unavailable"),json);}
    }
    private UUID account(String token){UUID owner=access.account(token);if(owner==null)throw new CloudException(401,"unauthorized","Verified account required");return owner;}
    private void enroll(UUID owner,Create body,HttpServletResponse response)throws IOException {
        if(body.name()==null||body.name().isBlank()||body.name().length()>80||body.name().chars().anyMatch(Character::isISOControl))throw new CloudException(422,"invalid_name","Use a printable bridge name of 1–80 characters");
        UUID id=UUID.randomUUID(),install=UUID.randomUUID();Credential issued=credentials.issue(id,install,owner,body.name());
        Bridge bridge=new Bridge(id,owner,install,body.name(),issued.id());
        try{hub.register(bridge);}catch(RuntimeException failure){try{credentials.revoke(issued.id());}catch(RuntimeException ignored){}throw failure;}
        // A lost enrollment response is not retried: list/revoke the named bridge, then enroll anew.
        write(response,201,new Enrollment(bridge,issued.token()));
    }
    private static String bearer(HttpServletRequest request){
        Enumeration<String> headers=request.getHeaders("Authorization");String header=headers!=null&&headers.hasMoreElements()?headers.nextElement():null;
        if(header==null||headers.hasMoreElements()||header.length()>8192||!header.regionMatches(true,0,"Bearer ",0,7))throw new CloudException(401,"unauthorized","Bearer authentication required");
        String token=header.substring(7);if(token.isBlank()||token.chars().anyMatch(c->c<=32||c==127))throw new CloudException(401,"unauthorized","Bearer authentication required");return token;
    }
    private static UUID uuid(String value){UUID result=UUID.fromString(value);if(!result.toString().equals(value))throw new IllegalArgumentException("Canonical UUID required");return result;}
    private JsonNode tree(HttpServletRequest request)throws IOException {
        String type=request.getContentType();if(type==null||!type.split(";",2)[0].trim().equalsIgnoreCase("application/json"))throw new CloudException(415,"unsupported_media_type","Use application/json");
        if(request.getContentLengthLong()>1_048_576)throw new CloudException(413,"body_too_large","Request exceeds 1 MiB");
        byte[] bytes=request.getInputStream().readNBytes(1_048_577);if(bytes.length>1_048_576)throw new CloudException(413,"body_too_large","Request exceeds 1 MiB");
        JsonNode node=json.readTree(bytes);if(node==null||!node.isObject())throw new CloudException(422,"invalid_request","A JSON object is required");return node;
    }
    private <T>T read(HttpServletRequest request,Class<T> type)throws IOException{return json.treeToValue(tree(request),type);}
    private void write(HttpServletResponse response,int status,Object data)throws IOException {response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");json.writeValue(response.getOutputStream(),data);}
    static void failure(HttpServletResponse response,CloudException error,ObjectMapper json)throws IOException {
        response.setStatus(error.status());response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
        if(error.status()==401)response.setHeader("WWW-Authenticate","Bearer");
        json.writeValue(response.getOutputStream(),Map.of("errorCode",error.code(),"message",error.getMessage()));
    }
}
