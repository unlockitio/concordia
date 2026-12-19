package org.concordia.babycdf;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Observed inventory, not an agenda, verification claim, or atomic GitHub snapshot. */
public record DiscoveryReport(Instant observedAt, Inventory pulls, Inventory issues) {
    public record Item(long number, String title) { }
    public enum StopReason {
        COMPLETE, PAGE_LIMIT, REQUEST_LIMIT, RESPONSE_LIMIT, TIME_LIMIT, CYCLE, UNSAFE_LINK,
        INVALID_RESPONSE, FORBIDDEN, RATE_LIMITED, HTTP_ERROR, TRANSPORT_ERROR, INTERRUPTED
    }
    public record Inventory(Set<Item> items, Set<Long> milestoneIssueNumbers,
                            Map<Long, String> milestoneRejections,
                            int requests, StopReason stopReason) {
        public Inventory {
            items = Set.copyOf(items);
            milestoneIssueNumbers = Set.copyOf(milestoneIssueNumbers);
            milestoneRejections = Collections.unmodifiableSortedMap(new TreeMap<>(milestoneRejections));
        }
        public int observedUniqueCount() { return items.size(); }
        public boolean complete() { return stopReason == StopReason.COMPLETE; }
    }
    public boolean complete() { return pulls.complete() && issues.complete(); }
}
