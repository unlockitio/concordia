package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import static org.concordia.babycdf.IntakeLedger.*;

/** Ledger API adapter using the existing atomic delegated choice, never voter actAs. */
public final class DelegatedVoteLedger implements DelegatedVoteService.Ledger {
    public interface Rpc extends AutoCloseable {
        @Override default void close() { }
        /** ACS must be queried with the configured delegate and already-authorized readAs visibility. */
        List<EventOuterClass.CreatedEvent> active(String module, String entity, String delegate, Set<String> authorizedReadAs) throws IOException;
        default List<EventOuterClass.CreatedEvent> knownProposals(Set<String> rounds, String delegate,
                Set<String> authorizedReadAs) throws IOException {
            if (rounds.isEmpty()) return List.of();
            throw new IOException("BLOCKED: cohort proposal lookup requires bounded history support; global open-topic scan is unavailable");
        }
        default List<EventOuterClass.CreatedEvent> proposal(String cid, String delegate, Set<String> readers) throws IOException {
            return active(RULE, "AgendaProposal", delegate, readers).stream()
                    .filter(event -> event.getContractId().equals(cid)).toList();
        }
        void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws IOException;
        /** Caller-supplied trusted ledger-time observation; Daml getTime independently enforces validity at cast. */
        Instant now();
    }
    static final String MODULE = "Cap.Examples.BabyCdf.DelegatedVote";
    static final String RULE = "Cap.Examples.BabyCdf.RuleVote";
    private final String opener, delegate, impl, user;
    private final Set<String> authorizedReadAs;
    private final Rpc rpc;
    private final DelegatedVoteJournal journal;
    private boolean committedRoundSubjects;
    DelegatedVoteLedger committedRoundSubjects() { committedRoundSubjects = true; return this; }
    public DelegatedVoteLedger(String opener, String impl, String user, Rpc rpc) {
        this(opener, opener, Set.of(), impl, user, rpc);
    }
    /** readAs parties must already be granted to the ledger user; this adapter grants no access. */
    public DelegatedVoteLedger(String opener, String delegate, Set<String> authorizedReadAs, String impl, String user, Rpc rpc) {
        this(opener, delegate, authorizedReadAs, impl, user, rpc, null);
    }
    /** Durable variant: the journal records cast intent before transmission. */
    public DelegatedVoteLedger(String opener, String delegate, Set<String> authorizedReadAs, String impl, String user, Rpc rpc, DelegatedVoteJournal journal) {
        if (opener.isBlank() || delegate.isBlank() || impl.isBlank()) throw new IllegalArgumentException("explicit ledger identity required");
        this.opener = opener; this.delegate = delegate; this.authorizedReadAs = Set.copyOf(authorizedReadAs);
        if (!delegate.equals(opener) && !this.authorizedReadAs.contains(opener))
            throw new IllegalArgumentException("non-opener delegate requires explicitly authorized opener readAs visibility");
        this.impl = impl; this.user = user; this.rpc = Objects.requireNonNull(rpc); this.journal = journal;
    }
    private List<EventOuterClass.CreatedEvent> active(String module, String entity) throws IOException {
        var rows = rpc.active(module, entity, delegate, authorizedReadAs);
        if (rows.size() > 10000) throw new IOException("bounded ACS exceeded");
        long bytes = 0; var seen = new HashSet<String>();
        for (var e : rows) {
            verifyActiveEvent(e, id(impl, module, entity), opener);
            bytes += e.getSerializedSize();
            if (bytes > 20000000 || !seen.add(e.getContractId())) throw new IOException("invalid ACS inventory");
        }
        return rows;
    }
    private void openerSigned(EventOuterClass.CreatedEvent event) throws IOException {
        if (!event.getSignatoriesList().equals(List.of(opener))) throw new IOException("unexpected opener signatories");
    }
    private EventOuterClass.CreatedEvent one(String module, String entity, String cid) throws IOException {
        var rows = (module.equals(RULE) && entity.equals("AgendaProposal")
                ? rpc.proposal(cid, delegate, authorizedReadAs) : active(module, entity)).stream()
                .filter(e -> e.getContractId().equals(cid)).toList();
        for (var event : rows) verifyActiveEvent(event, id(impl, module, entity), opener);
        if (rows.size() != 1) throw new IOException("active " + entity + " missing or ambiguous");
        return rows.getFirst();
    }
    private static String party(ValueOuterClass.Record r, String name) throws IOException {
        var v = field(r,name); if (!v.hasParty()) throw new IOException("expected party"); return v.getParty();
    }
    private static String cid(ValueOuterClass.Record r, String name) throws IOException {
        var v = field(r,name); if (!v.hasContractId()) throw new IOException("expected contract ID"); return v.getContractId();
    }
        private static Set<String> parties(ValueOuterClass.Record r, String name) throws IOException {
        var map = field(field(r,name).getRecord(),"map");
        var result = new HashSet<String>();
        if (!map.hasGenMap()) throw new IOException("expected party set");
        for (var e : map.getGenMap().getEntriesList()) {
            if (!e.getKey().hasParty() || !result.add(e.getKey().getParty())) throw new IOException("malformed party set");
        }
        return result;
    }
    private static List<DelegatedIdentityConfig.Identity> identities(ValueOuterClass.Record config) throws IOException {
        var v = field(config,"handles"); if (!v.hasList()) throw new IOException("expected handles");
        var result = new ArrayList<DelegatedIdentityConfig.Identity>();
        for (var pair : v.getList().getElementsList()) result.add(new DelegatedIdentityConfig.Identity(party(pair.getRecord(),"_1"),text(pair.getRecord(),"_2")));
        return List.copyOf(result);
    }
    private static Instant time(ValueOuterClass.Record r) throws IOException {
        return ServiceLedgerValues.deadline(r);
    }
    private static Instant time(ValueOuterClass.Record r, String name) throws IOException {
        var v = field(r,name); if (!v.hasTimestamp()) throw new IOException("expected timestamp");
        return Instant.ofEpochSecond(Math.floorDiv(v.getTimestamp(),1000000),Math.floorMod(v.getTimestamp(),1000000)*1000);
    }
    private static AttributedVoteInputs.Choice choice(ValueOuterClass.Value value) throws IOException {
        if (!value.hasVariant()) throw new IOException("expected vote variant");
        var v = value.getVariant();
        return switch(v.getConstructor()) {
            case "Absent" -> null;
            case "Abstained" -> AttributedVoteInputs.Choice.ABSTAIN;
            case "Voted" -> {
                if (!v.getValue().hasEnum()) throw new IOException("expected RuleVote enum");
                yield switch(v.getValue().getEnum().getConstructor()) {
                    case "Yes" -> AttributedVoteInputs.Choice.YES;
                    case "No" -> AttributedVoteInputs.Choice.NO;
                    default -> throw new IOException("invalid RuleVote");
                };
            }
            default -> throw new IOException("invalid vote");
        };
    }
    /** Reuses the exact pinned-snapshot decoder so a scanned subject is never a separate shape. */
    AttributedVoteInputs.Subject subjectOf(ValueOuterClass.Record proposal) throws IOException { return subject(proposal); }
    private AttributedVoteInputs.Subject subject(ValueOuterClass.Record proposal) throws IOException {
        var optional = field(proposal,"sourceSnapshot");
        if (!optional.hasOptional() || !optional.getOptional().hasValue() || !optional.getOptional().getValue().hasRecord())
            throw new IOException("proposal source snapshot required");
        var snapshot = optional.getOptional().getValue().getRecord();
        if (!party(snapshot,"opener").equals(opener) || !text(snapshot,"roundId").equals(text(proposal,"roundId")))
            throw new IOException("source snapshot binding mismatch");
        var observation = field(snapshot,"observation").getRecord();
        var kindValue = field(observation,"kind");
        if (!kindValue.hasEnum()) throw new IOException("expected source kind enum");
        String kind = switch(kindValue.getEnum().getConstructor()) {
            case "SourceProposal" -> "proposal";
            case "SourceMilestone" -> "milestone";
            default -> throw new IOException("invalid source kind");
        };
        long number = number(observation,"number");
        String url = text(observation,"sourceUrl");
        java.net.URI uri;
        try { uri = java.net.URI.create(url); } catch (IllegalArgumentException e) { throw new IOException("invalid source URL",e); }
        String[] path = uri.getPath() == null ? new String[0] : uri.getPath().split("/",-1);
        if (!"https".equals(uri.getScheme()) || !"github.com".equals(uri.getRawAuthority())
                || uri.getRawQuery()!=null || uri.getRawFragment()!=null || path.length!=5
                || path[1].isBlank() || path[2].isBlank() || !path[3].equals(kind.equals("proposal")?"pull":"issues")
                || !path[4].equals(Long.toString(number))) throw new IOException("source URL identity mismatch");
        var pin = field(snapshot,"pin");
        if (!pin.hasVariant()) throw new IOException("source pin required");
        String sha;
        if (kind.equals("proposal") && pin.getVariant().getConstructor().equals("ProposalPin"))
            sha = text(pin.getVariant().getValue().getRecord(),"headCommit");
        else if (kind.equals("milestone") && pin.getVariant().getConstructor().equals("DeliveryPin"))
            sha = text(pin.getVariant().getValue().getRecord(),"deliveryCommit");
        else throw new IOException("source pin kind mismatch or blocked source");
        if (!sha.matches("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}")) throw new IOException("invalid source pin SHA");
        return new AttributedVoteInputs.Subject(path[1]+"/"+path[2],number,kind,sha);
    }
    @Override public DelegatedVoteService.Snapshot read(String authorizationCid, String proposalCid) throws IOException {
        var ae = one(MODULE,"ActiveIntakeAuthorization",authorizationCid); var a = ae.getCreateArguments();
        var config = field(a,"config").getRecord();
        String governorCid = cid(config,"governorCid");
        var ge = one(RULE,"AgendaGovernor",governorCid); var g = ge.getCreateArguments();
        var pe = one(RULE,"AgendaProposal",proposalCid); var p = pe.getCreateArguments();
    if (committedRoundSubjects) {
        var receipt = OpenRoundReceipts.linked(OpenRoundReceipts.validated(active(RULE, "AgendaRoundReceipt"), opener, RoundAuthorityCodec.LEDGER),
                active(RULE, "AgendaAction")).get(text(p, "roundId"));
        if (receipt == null || !field(receipt, "actionCid").equals(field(p, "actionCid")))
            throw new IOException("BLOCKED: authoritative ballot round receipt missing or mismatched");
        var pinned = ValueOuterClass.Record.newBuilder(p).clearFields();
        for (var entry : p.getFieldsList()) if (!entry.getLabel().equals("sourceSnapshot")) pinned.addFields(entry);
        pinned.addFields(f("sourceSnapshot", field(receipt, "sourceSnapshot")));
        p = pinned.build();
    }
        var expectedSigners = new HashSet<String>(); expectedSigners.add(opener);
        identities(config).forEach(identity -> expectedSigners.add(identity.party()));
        if (!new HashSet<>(ae.getSignatoriesList()).equals(expectedSigners)) throw new IOException("collective signatories mismatch");
        if (!party(a,"opener").equals(opener) || !party(a,"authorizedDelegate").equals(delegate)) throw new IOException("configured delegate mismatch");
        openerSigned(ge); openerSigned(pe);
        var consentIds = new ArrayList<String>();
        var consentValue = field(a,"consentCids");
        if (!consentValue.hasList()) throw new IOException("expected consent IDs");
        for (var v : consentValue.getList().getElementsList()) {
            if (!v.hasContractId()) throw new IOException("invalid consent ID"); consentIds.add(v.getContractId());
        }
        var consents = new ArrayList<DelegatedVoteService.Consent>();
        for (String consentId : consentIds) {
            var e = one(MODULE,"DelegatedVoteConsent",consentId); var c = e.getCreateArguments(); var cc = field(c,"config").getRecord();
            if (!new HashSet<>(e.getSignatoriesList()).equals(new HashSet<>(List.of(party(c,"authorizedDelegate"),party(c,"voter"))))) throw new IOException("consent signatories mismatch");
            consents.add(new DelegatedVoteService.Consent(consentId,party(c,"opener"),party(c,"voter"),party(c,"authorizedDelegate"),cid(cc,"governorCid"),text(c,"configDigest"),identities(cc),time(c,"validFrom"),time(c,"expiresAt")));
        }
        var ballots = new ArrayList<DelegatedVoteService.Ballot>();
        for (var e : active(RULE,"AgendaBallot")) {
            var b = e.getCreateArguments();
            openerSigned(e);
            if (text(b,"roundId").equals(text(p,"roundId"))) ballots.add(new DelegatedVoteService.Ballot(e.getContractId(),party(b,"opener"),party(b,"voter"),text(b,"roundId"),cid(b,"actionCid"),time(b),choice(field(b,"vote"))));
        }
        var receipts = new ArrayList<DelegatedVoteService.Receipt>();
        for (var e : active(MODULE,"DelegatedVoteEvidence")) {
            var r = e.getCreateArguments(); var evidence = field(r,"evidence").getRecord();
            // `sha` is the declared trailing Optional of the vote Evidence record, so the Ledger
            // API elides it when the subject carries no SHA. An absent field is that None.
            var sha = IntakeLedger.optionalField(evidence,"sha");
            if (!new HashSet<>(e.getSignatoriesList()).equals(new HashSet<>(List.of(party(r,"authorizedDelegate"),party(r,"voter"))))) throw new IOException("receipt signatories mismatch");
            receipts.add(new DelegatedVoteService.Receipt(e.getContractId(),party(r,"opener"),party(r,"voter"),party(r,"authorizedDelegate"),cid(r,"governorCid"),cid(r,"proposalCid"),text(r,"configDigest"),text(r,"roundId"),cid(r,"ballotCid"),choice(field(r,"option")),new AttributedVoteInputs.Evidence(text(evidence,"reference"),text(evidence,"voteId"),sha.getOptional().hasValue()?sha.getOptional().getValue().getText():"")));
        }
        return new DelegatedVoteService.Snapshot(rpc.now(),new DelegatedVoteService.Governor(governorCid,party(g,"opener"),parties(g,"permanent"),parties(g,"alternates")),
                new DelegatedVoteService.Authorization(authorizationCid,party(a,"opener"),party(a,"authorizedDelegate"),governorCid,text(a,"configDigest"),identities(config),List.copyOf(consentIds),time(a,"validFrom"),time(a,"expiresAt")),List.copyOf(consents),
                new DelegatedVoteService.Proposal(proposalCid,party(p,"opener"),text(p,"roundId"),cid(p,"actionCid"),time(p),parties(p,"members"),subject(p)),List.copyOf(ballots),List.copyOf(receipts));
    }
    static ValueOuterClass.Value option(AttributedVoteInputs.Choice choice) {
        var unit = ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance()).build();
        Objects.requireNonNull(choice, "participating choice required");
        var inner = ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder().setConstructor(choice == AttributedVoteInputs.Choice.YES ? "Yes" : "No")).build();
        return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor(choice == AttributedVoteInputs.Choice.ABSTAIN ? "Abstained" : "Voted").setValue(choice == AttributedVoteInputs.Choice.ABSTAIN ? unit : inner)).build();
    }
    private static ValueOuterClass.Value contract(String cid) { return ValueOuterClass.Value.newBuilder().setContractId(cid).build(); }
    @Override public void cast(String actor, String authorizationCid, String consentCid, String proposalCid, String ballotCid, AttributedVoteInputs.Ballot vote) throws IOException {
        cast(actor,authorizationCid,consentCid,proposalCid,ballotCid,vote,"");
    }
    /**
     * Round-scoped cast. The round supplies the stable command identity; an empty round keeps the
     * legacy per-attempt identity for callers that have not been migrated.
     */
    @Override public void cast(String actor, String authorizationCid, String consentCid, String proposalCid, String ballotCid, AttributedVoteInputs.Ballot vote, String roundId) throws IOException {
        if (!delegate.equals(actor)) throw new IOException("configured delegate submission required");
        DelegatedVoteService.evidence(vote.subject(),vote.evidence());
        var sha = ValueOuterClass.Optional.newBuilder(); if (!vote.evidence().sha().isEmpty()) sha.setValue(txt(vote.evidence().sha()));
        var evidence = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder().addFields(f("reference",txt(vote.evidence().url()))).addFields(f("voteId",txt(vote.evidence().commentOrVoteId()))).addFields(f("sha",ValueOuterClass.Value.newBuilder().setOptional(sha).build()))).build();
        var owner = txt(vote.party());
        var args = ValueOuterClass.Record.newBuilder().addFields(f("consentCid",contract(consentCid))).addFields(f("proposalCid",contract(proposalCid))).addFields(f("ballotCid",contract(ballotCid))).addFields(f("ownerId",owner)).addFields(f("option",option(vote.choice()))).addFields(f("evidence",evidence));
        var exercise = CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(id(impl,MODULE,"ActiveIntakeAuthorization")).setContractId(authorizationCid).setChoice("RecordDelegatedVote").setChoiceArgument(ValueOuterClass.Value.newBuilder().setRecord(args));
        // Identity binds authorization, round, owner, choice and evidence, never an Intake run,
        // so a later pass or a restart reuses it without new consents.
        String commandId = roundId == null || roundId.isBlank()
                ? UUID.randomUUID().toString()
                : DelegatedVoteCommand.commandId(authorizationCid,roundId,vote);
        var request = CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder().setUserId(user).setCommandId(commandId).addActAs(delegate).addAllReadAs(authorizedReadAs).addCommands(CommandsOuterClass.Command.newBuilder().setExercise(exercise))).build();
        // Durable intent precedes transmission: an absent contract after a restart never proves
        // that no submission was in flight. A persistence failure means no RPC happened.
        if (journal != null) {
            DelegatedVoteJournal.Outcome intent;
            try { intent = journal.recordIntent(commandId,request.toByteArray()); }
            catch (IOException failure) { throw new PreTransmission("delegated vote intent not durable; no submission attempted",failure); }
            // Only a newly created intent authorizes transmission. An existing intent means a
            // previous attempt may already be in flight or landed: reconcile by reading durable
            // ledger state. Command-ID deduplication is not a licence to send a second time.
            if (intent != DelegatedVoteJournal.Outcome.RECORDED)
                throw new OutstandingIntent("existing durable intent for this vote; reconcile ledger state, no resubmission");
        }
        rpc.submit(request);
    }
    /** Persistence failed before any RPC, so the caller may fail without uncertainty. */
    public static final class PreTransmission extends IOException {
        PreTransmission(String message, Throwable cause) { super(message,cause); }
    }
    /** A durable intent already exists, so this attempt must not transmit again. */
    public static final class OutstandingIntent extends IOException {
        OutstandingIntent(String message) { super(message); }
    }
}
