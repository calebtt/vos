package com.vos.actuator.memory;

import java.io.IOException;

/**
 * Seals the OwnerMemory file at rest (§3.11). {@link #seal} turns the plain store into the bytes
 * written to disk and {@link #open} reverses it; {@code open} must throw when the bytes were not
 * produced by {@code seal} with the same key (an authenticated cipher such as AES-GCM does), so a
 * tampered file fails closed instead of loading.
 *
 * <p>{@link #PASSTHROUGH} is for the JVM tests, where the store still carries its own SHA-256 so a
 * tampered file is caught there too. On the device the actuator passes a {@link KeystoreSealer}.
 */
public interface Sealer {
    byte[] seal(byte[] plain) throws IOException;

    byte[] open(byte[] sealed) throws IOException;

    /** No sealing: the bytes on disk are the plain store (the JVM tests). */
    Sealer PASSTHROUGH = new Sealer() {
        @Override
        public byte[] seal(byte[] plain) {
            return plain.clone();
        }

        @Override
        public byte[] open(byte[] sealed) {
            return sealed.clone();
        }
    };
}
