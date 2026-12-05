package com.zl.ai.gladosclaw.web.session;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Persistent per-user display preferences for Web chat sessions. */
public final class SessionPreferencesStore {
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Preference> preferences = new LinkedHashMap<>();

    public SessionPreferencesStore(String workspace) {
        this.file = workspace == null || workspace.isBlank()
                ? null : Path.of(workspace, "web", "session-preferences.json");
        load();
    }

    public synchronized Preference get(String username, String sessionKey) {
        Preference preference = preferences.get(compositeKey(username, sessionKey));
        return preference == null ? null : preference.copy();
    }

    /** Updates only the fields supplied by the caller; omitted fields retain their value. */
    public synchronized Preference update(String username, String sessionKey,
                                          Boolean starred, Boolean pinned) {
        String compositeKey = compositeKey(username, sessionKey);
        Preference current = preferences.get(compositeKey);
        if (current == null) current = new Preference(username, sessionKey);
        if (starred != null) current.starred = starred;
        if (pinned != null) current.pinned = pinned;

        // Keep an explicit all-false entry so an older browser's localStorage
        // value cannot overwrite a deliberate unstar/unpin made elsewhere.
        preferences.put(compositeKey, current);
        save();
        return current.copy();
    }

    public synchronized void deleteSession(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) return;
        boolean changed = false;
        Iterator<Map.Entry<String, Preference>> iterator = preferences.entrySet().iterator();
        while (iterator.hasNext()) {
            if (sessionKey.equals(iterator.next().getValue().sessionKey)) {
                iterator.remove();
                changed = true;
            }
        }
        if (changed) save();
    }

    private String compositeKey(String username, String sessionKey) {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("username is required");
        if (sessionKey == null || sessionKey.isBlank()) throw new IllegalArgumentException("sessionKey is required");
        return username + "\u0000" + sessionKey;
    }

    private void load() {
        if (file == null) return;
        try {
            List<Preference> loaded = AtomicJsonStore.readJsonOrNull(file, mapper,
                    new TypeReference<List<Preference>>() {});
            if (loaded != null) {
                for (Preference preference : loaded) {
                    if (preference == null || preference.username == null || preference.username.isBlank()
                            || preference.sessionKey == null || preference.sessionKey.isBlank()) continue;
                    preferences.put(compositeKey(preference.username, preference.sessionKey), preference);
                }
            }
        } catch (RuntimeException ignored) {
            // Metadata failure must not make the normal session store unavailable.
        }
    }

    private void save() {
        if (file == null) return;
        try {
            AtomicJsonStore.write(file, mapper.writeValueAsString(new ArrayList<>(preferences.values())));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist session preferences", e);
        }
    }

    public static class Preference {
        public String username;
        public String sessionKey;
        public boolean starred;
        public boolean pinned;

        public Preference() {}

        Preference(String username, String sessionKey) {
            this.username = username;
            this.sessionKey = sessionKey;
        }

        public Preference copy() {
            Preference copy = new Preference(username, sessionKey);
            copy.starred = starred;
            copy.pinned = pinned;
            return copy;
        }
    }
}
