package com.vos.vtb;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Test audit sink that keeps every event in order. */
final class RecordingAudit implements VtbAudit {
    static final class Event {
        final String name;
        final Map<String, String> fields;

        Event(String name, Map<String, String> fields) {
            this.name = name;
            this.fields = fields;
        }
    }

    final List<Event> events = new ArrayList<>();

    @Override
    public void record(String event, Map<String, String> fields) {
        events.add(new Event(event, fields));
    }

    List<Event> named(String name) {
        List<Event> out = new ArrayList<>();
        for (Event e : events) {
            if (e.name.equals(name)) {
                out.add(e);
            }
        }
        return out;
    }

    Event last(String name) {
        List<Event> l = named(name);
        return l.isEmpty() ? null : l.get(l.size() - 1);
    }
}
