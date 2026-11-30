package de.drremote.dsp408controller.http;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Map;
import java.nio.charset.StandardCharsets;
import javax.servlet.ServletException;
import javax.servlet.http.*;
import org.osgi.service.component.annotations.*;
import org.osgi.service.http.*;

/** Serves the bundle's same-origin LAN interface without filesystem access. */
@Component(immediate = true, service = {}, configurationPid = "de.drremote.dsp408.web")
public final class DspWebAppServlet extends HttpServlet {
    static final String HTTP_ALIAS="/app";
    private static final Map<String,String> HOST_ASSETS=Map.of(
            "/model.mjs","text/javascript","/links.mjs","text/javascript","/processing.mjs","text/javascript","/registry.html","text/html","/registry.mjs","text/javascript");
    private static final String LOCAL_ASSISTANT = "http://127.0.0.1:17840";
    private volatile String assistantSources = LOCAL_ASSISTANT;
    private volatile boolean readOnly;

    private static String assistantSources(Object configured) {
        String origin = String.valueOf(configured).trim();
        if (origin.isEmpty()) return LOCAL_ASSISTANT;
        URI uri = URI.create(origin);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || !uri.getRawPath().isEmpty() || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || origin.endsWith(":")) {
            throw new IllegalArgumentException("assistantOrigin must be an exact HTTPS origin");
        }
        return LOCAL_ASSISTANT + " " + origin;
    }

    private HttpService httpService;
    private boolean registered;

    @Reference void bindHttpService(HttpService service){httpService=service;}
    void unbindHttpService(HttpService service){if(httpService==service)httpService=null;}
    @Activate synchronized void activate(Map<String,Object> configuration) throws ServletException,NamespaceException {
        modified(configuration);
    }
    @Modified synchronized void modified(Map<String,Object> configuration) throws ServletException,NamespaceException {
        assistantSources = assistantSources(configuration.getOrDefault("assistantOrigin", ""));
        readOnly=Boolean.parseBoolean(String.valueOf(configuration.getOrDefault("readOnly",false)));
        boolean enabled=Boolean.parseBoolean(String.valueOf(configuration.getOrDefault("enabled",false)).trim());
        if(enabled&&!registered){httpService.registerServlet(HTTP_ALIAS,this,null,null);registered=true;}
        else if(!enabled)deactivate();
    }
    @Deactivate synchronized void deactivate(){
        if(!registered||httpService==null)return;
        try{httpService.unregister(HTTP_ALIAS);}catch(IllegalArgumentException alreadyRemoved){/* Already gone. */}
        finally{registered=false;}
    }
    @Override protected void doGet(HttpServletRequest request,HttpServletResponse response)throws IOException {
        response.setHeader("Cache-Control","no-store");
        response.setHeader("X-Content-Type-Options","nosniff");
        response.setHeader("Referrer-Policy","no-referrer");
        response.setHeader("Content-Security-Policy","default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self' https://api.openai.com/v1/responses "+assistantSources+"; base-uri 'self'; form-action 'self'; frame-ancestors 'none'");
        String path=request.getPathInfo();
        if(path==null||path.isEmpty()){response.sendRedirect(request.getContextPath()+HTTP_ALIAS+"/");return;}
        boolean entry=path.equals("/")||path.equals("/index.html")||path.equals("/console/index.html");
        String type=entry?"text/html":HOST_ASSETS.get(path);
        if(type==null && path.matches("/console/[a-z][a-z0-9-]*\\.(?:js|css|json|svg)")) {
            type=switch(path.substring(path.lastIndexOf('.')+1)) {
                case "js" -> "text/javascript";
                case "css" -> "text/css";
                case "svg" -> "image/svg+xml";
                default -> "application/json";
            };
        }
        if(type==null){response.sendError(404);return;}
        String resource=entry?"/web/console/index.html":"/web"+path;
        try(InputStream stream=getClass().getResourceAsStream(resource)) {
            if(stream==null){response.sendError(404);return;}
            byte[] bytes=stream.readAllBytes();
            if(entry) {
                String html=new String(bytes,StandardCharsets.UTF_8);
                if(!path.startsWith("/console/"))html=html.replace("<head>","<head><base href=\"./console/\">");
                html=html.replace("<body>","<body data-console-host=\"true\" data-read-only=\""+readOnly+"\">");
                bytes=html.getBytes(StandardCharsets.UTF_8);
            }
            response.setStatus(200);response.setContentType(type);
            response.setCharacterEncoding("UTF-8");response.setContentLength(bytes.length);response.getOutputStream().write(bytes);
        }
    }
}
