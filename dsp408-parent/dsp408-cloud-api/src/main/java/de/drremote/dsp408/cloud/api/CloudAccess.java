package de.drremote.dsp408.cloud.api;
import java.util.UUID;
/** Resolves a verified account. Unavailable or rejected identity must fail closed. */
public interface CloudAccess { UUID account(String bearerToken); }
