package de.drremote.dsp408.cloud.api;
public final class CloudException extends RuntimeException {
    private final int status;
    private final String code;
    public CloudException(int status, String code, String message) { super(message); this.status=status; this.code=code; }
    public int status() { return status; }
    public String code() { return code; }
}
