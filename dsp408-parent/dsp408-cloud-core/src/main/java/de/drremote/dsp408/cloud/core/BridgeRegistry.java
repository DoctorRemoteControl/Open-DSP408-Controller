package de.drremote.dsp408.cloud.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.drremote.dsp408.cloud.api.CloudModels.Bridge;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.file.StandardOpenOption.*;

/** One owning JVM, atomic ownership updates, no machine tokens in this file. */
final class BridgeRegistry implements AutoCloseable {
    private final Path file;
    private final FileChannel channel;
    private final FileLock lock;
    private final ObjectMapper json=new ObjectMapper();
    private Map<UUID,Bridge> bridges;
    record Document(int schemaVersion,List<Bridge> bridges) { }

    BridgeRegistry(Path path) throws IOException {
        file=path.toAbsolutePath().normalize();Files.createDirectories(file.getParent());
        Path lockFile=file.resolveSibling(file.getFileName()+".lock");
        if(Files.isSymbolicLink(file)||Files.isSymbolicLink(lockFile))throw new IOException("Registry symlinks are unsupported");
        channel=FileChannel.open(lockFile,CREATE,WRITE);
        FileLock acquired;
        try { acquired=channel.tryLock();if(acquired==null)throw new IOException("Bridge registry already in use"); }
        catch(IOException|RuntimeException failure){channel.close();throw failure;}
        lock=acquired;
        try {
            bridges=new LinkedHashMap<>();
            if(Files.exists(file)) {
                byte[] bytes;
                try(var input=Files.newInputStream(file)){bytes=input.readNBytes(1_048_577);}
                if(bytes.length>1_048_576)throw new IOException("Bridge registry exceeds size limit");
                Document doc=json.readValue(bytes,Document.class);
                if(doc.schemaVersion()!=1||doc.bridges()==null||doc.bridges().size()>128)throw new IOException("Invalid bridge registry schema or capacity");
                Set<UUID> credentials=new HashSet<>(),installs=new HashSet<>();
                for(Bridge bridge:doc.bridges()) {
                    validate(bridge);
                    if(bridges.putIfAbsent(bridge.id(),bridge)!=null||!credentials.add(bridge.credentialId())||!installs.add(bridge.installId()))throw new IOException("Duplicate bridge identity");
                }
            }
        }catch(IOException|RuntimeException failure){close();throw failure;}
    }
    static void validate(Bridge bridge) {
        Objects.requireNonNull(bridge);Objects.requireNonNull(bridge.id());Objects.requireNonNull(bridge.ownerId());
        Objects.requireNonNull(bridge.installId());Objects.requireNonNull(bridge.credentialId());
        if(bridge.name()==null||bridge.name().isBlank()||bridge.name().length()>80||bridge.name().chars().anyMatch(Character::isISOControl))throw new IllegalArgumentException("Bridge name must contain 1–80 printable characters");
    }
    Map<UUID,Bridge> snapshot(){return Map.copyOf(bridges);}
    void replace(Map<UUID,Bridge> replacement) throws IOException {
        Path temporary=Files.createTempFile(file.getParent(),".bridges-",".tmp");
        try {
            byte[] payload=json.writeValueAsBytes(new Document(1,List.copyOf(replacement.values())));
            try(var output=FileChannel.open(temporary,WRITE,TRUNCATE_EXISTING)){
                var buffer=java.nio.ByteBuffer.wrap(payload);while(buffer.hasRemaining())output.write(buffer);output.force(true);
            }
            Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            bridges=new LinkedHashMap<>(replacement);
        }finally{Files.deleteIfExists(temporary);}
    }
    @Override public void close(){try{lock.release();}catch(IOException ignored){}try{channel.close();}catch(IOException ignored){}}
}
