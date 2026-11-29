package com.vos.actuator.teach;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Owner-controlled store of {@link LearnedSkill}s (M3-TEACH-01, decision 44): save, list, inspect,
 * and forget ("forget skill X"), persisted as JSON so skills survive restart.
 *
 * <p>Writes are atomic (temp file then rename). On load, each skill is re-validated; a corrupt or
 * tampered entry is skipped and audited ({@code teach.skill_rejected}) rather than trusted.
 */
public final class SkillLibrary {
    public static final int MAX_SKILLS = 128;

    private final File file;
    private final Consumer<Map<String, Object>> audit;
    private final Map<String, LearnedSkill> skills = new LinkedHashMap<>();

    /**
     * @param file JSON file to persist to, or {@code null} for an in-memory library.
     * @param audit audit sink (may be {@code null}).
     */
    public SkillLibrary(File file, Consumer<Map<String, Object>> audit) {
        this.file = file;
        this.audit = audit == null ? e -> { } : audit;
        load();
    }

    /** Saves (or replaces) a skill. Throws {@link IllegalStateException} when the library is full. */
    public synchronized void save(LearnedSkill skill) throws IOException {
        if (skill == null) {
            throw new IllegalArgumentException("skill required");
        }
        if (!skills.containsKey(skill.skillId()) && skills.size() >= MAX_SKILLS) {
            throw new IllegalStateException("skill library full");
        }
        LearnedSkill previous = skills.put(skill.skillId(), skill);
        try {
            persist();
        } catch (IOException e) {
            if (previous == null) {
                skills.remove(skill.skillId());
            } else {
                skills.put(skill.skillId(), previous);
            }
            throw e;
        }
        emit("teach.skill_saved", skill.skillId());
    }

    public synchronized LearnedSkill get(String skillId) {
        return skills.get(skillId);
    }

    /** Skill ids in save order. */
    public synchronized List<String> list() {
        return new ArrayList<>(skills.keySet());
    }

    /** Finds a skill by its trigger phrase (case-insensitive, trimmed), or {@code null}. */
    public synchronized LearnedSkill findByTrigger(String phrase) {
        if (phrase == null) {
            return null;
        }
        String norm = phrase.trim();
        for (LearnedSkill s : skills.values()) {
            if (s.triggerPhrase().equalsIgnoreCase(norm)) {
                return s;
            }
        }
        return null;
    }

    /** Owner "forget skill X": removes and persists. Returns {@code false} when unknown. */
    public synchronized boolean forget(String skillId) throws IOException {
        LearnedSkill removed = skills.remove(skillId);
        if (removed == null) {
            return false;
        }
        try {
            persist();
        } catch (IOException e) {
            skills.put(skillId, removed);
            throw e;
        }
        emit("teach.skill_forgotten", skillId);
        return true;
    }

    public synchronized int size() {
        return skills.size();
    }

    private void load() {
        if (file == null || !file.exists()) {
            return;
        }
        JSONArray arr;
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            arr = new JSONObject(text).getJSONArray("skills");
        } catch (IOException | JSONException e) {
            emit("teach.library_unreadable", null);
            return;
        }
        for (int i = 0; i < arr.length() && skills.size() < MAX_SKILLS; i++) {
            try {
                LearnedSkill s = LearnedSkill.fromJson(arr.getJSONObject(i));
                skills.put(s.skillId(), s);
            } catch (IllegalArgumentException | JSONException e) {
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("event", "teach.skill_rejected");
                ev.put("index", i);
                audit.accept(ev);
            }
        }
    }

    private void persist() throws IOException {
        if (file == null) {
            return;
        }
        JSONArray arr = new JSONArray();
        for (LearnedSkill s : skills.values()) {
            arr.put(s.toJson());
        }
        String json;
        try {
            JSONObject root = new JSONObject();
            root.put("version", LearnedSkill.JSON_VERSION);
            root.put("skills", arr);
            json = root.toString(2);
        } catch (JSONException e) {
            throw new IOException("could not encode skills", e);
        }
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null) {
            Files.createDirectories(parent.toPath());
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private void emit(String event, String skillId) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("event", event);
        if (skillId != null) {
            ev.put("skillId", skillId);
        }
        audit.accept(ev);
    }
}
