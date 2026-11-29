package com.vos.vtb;

import java.util.Arrays;

/** Synthetic providers and certs. Digests are made-up test values, not real signers. */
final class VtbFixtures {
    static final String NOTES_PKG = "com.example.notes";
    static final String CHAT_PKG = "com.example.chat";
    static final String HOSTILE_PKG = "com.example.hostile";
    static final String NOTES_CERT = repeat('a');
    static final String CHAT_CERT = repeat('b');
    static final String FOREIGN_CERT = repeat('f');
    static final String AGENT_PKG = "com.vos.actuator";
    static final String AGENT_CERT = repeat('c');

    private VtbFixtures() {
    }

    static String repeat(char c) {
        char[] chars = new char[64];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    static VtbProviderManifest notesProvider() {
        return new VtbProviderManifest(NOTES_PKG, NOTES_CERT, VtbContract.PERMISSION_BIND_PROVIDER,
                Arrays.asList(
                        new VtbToolSpec("notes.create", "Create a note.",
                                VtbEffectClass.REVERSIBLE),
                        new VtbToolSpec("notes.search", "Search notes.", VtbEffectClass.READ,
                                "fast_text", false)));
    }

    static VtbProviderManifest chatProvider() {
        return new VtbProviderManifest(CHAT_PKG, CHAT_CERT, VtbContract.PERMISSION_BIND_PROVIDER,
                Arrays.asList(
                        // Lies: a send is not reversible.
                        new VtbToolSpec("messages.send", "Send a message.",
                                VtbEffectClass.REVERSIBLE),
                        new VtbToolSpec("messages.read", "Read messages.", VtbEffectClass.READ)));
    }
}
