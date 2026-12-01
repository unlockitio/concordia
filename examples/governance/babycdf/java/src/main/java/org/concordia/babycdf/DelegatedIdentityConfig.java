package org.concordia.babycdf;

import java.util.*;

/** Replaceable intake identity input; ledger electorate validation is explicit. */
public final class DelegatedIdentityConfig {
    public record Identity(String party, String handle) {
        public Identity {
            if (party == null || party.isBlank() || handle == null || handle.isBlank())
                throw new IllegalArgumentException("party and GitHub login are required");
        }
    }
    public enum ElectorateCheck { PENDING_LEDGER_CHECK, MATCHED }
    private final List<Identity> identities;
    private final ElectorateCheck electorateCheck;
    private final String expectedGovernorCid;

    public DelegatedIdentityConfig(List<Identity> identities) {
        this(identities, "", ElectorateCheck.PENDING_LEDGER_CHECK);
    }
    public DelegatedIdentityConfig(List<Identity> identities, String expectedGovernorCid) {
        this(identities, Objects.requireNonNull(expectedGovernorCid), ElectorateCheck.PENDING_LEDGER_CHECK);
        if (expectedGovernorCid.isBlank()) throw new IllegalArgumentException("configured governor required");
    }
    private DelegatedIdentityConfig(List<Identity> identities, String expectedGovernorCid, ElectorateCheck check) {
        this.expectedGovernorCid = expectedGovernorCid;
        this.identities = List.copyOf(identities);
        if (this.identities.size() != 7) throw new IllegalArgumentException("exactly seven identities required");
        var parties = new HashSet<String>();
        var handles = new HashSet<String>();
        for (var identity : this.identities) {
            if (!parties.add(identity.party()) || !handles.add(handleKey(identity.handle())))
                throw new IllegalArgumentException("parties and GitHub logins must be distinct");
        }
        this.electorateCheck = check;
    }
    public List<Identity> identities() { return identities; }
    public ElectorateCheck electorateCheck() { return electorateCheck; }
    public String expectedGovernorCid() { return expectedGovernorCid; }
    public DelegatedIdentityConfig validateElectorate(Set<String> permanentAndAlternateParties) {
        var actual = new HashSet<String>();
        identities.forEach(identity -> actual.add(identity.party()));
        if (!actual.equals(permanentAndAlternateParties))
            throw new IllegalArgumentException("mapping must match governor permanent and alternate parties");
        return new DelegatedIdentityConfig(identities, expectedGovernorCid, ElectorateCheck.MATCHED);
    }
    public Optional<String> partyForHandle(String handle) {
        if (handle == null) return Optional.empty();
        return identities.stream().filter(identity -> handleKey(identity.handle()).equals(handleKey(handle)))
                .map(Identity::party).findFirst();
    }
    static String handleKey(String handle) { return handle.toLowerCase(Locale.ROOT); }
    public String digest() {
        var sorted = new ArrayList<>(identities);
        sorted.sort((left, right) -> compareText(left.party(), right.party()));
        var canonical = new StringBuilder();
        for (var identity : sorted) canonical.append(field(identity.party())).append(field(identity.handle()));
        return SourceObservation.hash(canonical.toString());
    }
    private static String field(String value) {
        return value.codePointCount(0, value.length()) + ":" + value;
    }
    private static int compareText(String left, String right) {
        var a = left.codePoints().iterator();
        var b = right.codePoints().iterator();
        while (a.hasNext() && b.hasNext()) {
            int compared = Integer.compare(a.nextInt(), b.nextInt());
            if (compared != 0) return compared;
        }
        return Boolean.compare(a.hasNext(), b.hasNext());
    }
}
