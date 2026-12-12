package logattack.fu1;

import java.util.*;

/** [FU1 NEW] Runs several rules over a batch of lines; malformed lines are counted, not fatal. */
public class Analyzer {
    private final List<WindowRule> rules;

    public record Report(Map<String, List<String>> flagged, int malformed, Map<String, Integer> rejectedByReason) {}

    public Analyzer(List<WindowRule> rules) { this.rules = rules; }

    /** For each rule (in name order), the sorted IPs it flagged. Rules with no hits map to an empty list. */
    public Report analyze(List<String> lines) {
        LogParser parser = new LogParser();
        List<Event> events = new ArrayList<>();
        for (String line : lines) parser.parse(line).ifPresent(events::add);
        events.sort(Comparator.comparingLong(Event::time));

        Map<String, Set<String>> hits = new TreeMap<>();
        for (WindowRule r : rules) {
            r.reset();                                              // analyze() may be called more than once
            hits.put(r.name(), new TreeSet<>());
        }
        for (Event e : events) {
            for (WindowRule r : rules) if (r.onEvent(e)) hits.get(r.name()).add(e.ip());
        }
        Map<String, List<String>> flagged = new TreeMap<>();
        hits.forEach((rule, ips) -> flagged.put(rule, new ArrayList<>(ips)));
        return new Report(flagged, parser.malformed(), parser.rejected());
    }
}
