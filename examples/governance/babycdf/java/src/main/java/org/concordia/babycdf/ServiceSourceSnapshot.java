// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.ValueOuterClass;
import java.io.IOException;
import static org.concordia.babycdf.ServiceLedgerValues.*;

final class ServiceSourceSnapshot {
    private ServiceSourceSnapshot() {}

    static boolean validate(String opener, ValueOuterClass.Value agenda, ValueOuterClass.Value optional,
            String round) throws IOException {
        if (!agenda.hasVariant() || !java.util.Set.of("Grant", "Milestone").contains(agenda.getVariant().getConstructor()))
            throw new IOException("BLOCKED: not a source agenda");
        if (!optional.hasOptional() || !optional.getOptional().hasValue() || !optional.getOptional().getValue().hasRecord())
            throw new IOException("BLOCKED: source snapshot required");
        var snapshot = optional.getOptional().getValue().getRecord();
        var observation = record(snapshot, "observation");
        SourceCatalogueCodec.observation(observation);
        var subject = agenda.getVariant().getValue().getRecord();
        String kind = agenda.getVariant().getConstructor().equals("Grant") ? "proposal" : "milestone";
        String sourceKind = kind.equals("proposal") ? "SourceProposal" : "SourceMilestone";
        if (!party(snapshot, "opener").equals(opener)
                || (round != null && !IntakeLedger.text(snapshot, "roundId").equals(round))
                || IntakeLedger.text(snapshot, "roundId").isEmpty()
                || IntakeLedger.number(snapshot, "originalProposal") <= 0
                || !IntakeLedger.text(subject, "kind").equals(kind)
                || !IntakeLedger.text(subject, "url").equals(IntakeLedger.text(observation, "sourceUrl"))
                || !value(observation, "kind").hasEnum()
                || !value(observation, "kind").getEnum().getConstructor().equals(sourceKind))
            throw new IOException("BLOCKED: agenda source binding mismatch");
        long version = IntakeLedger.number(snapshot, "version");
        var previous = value(snapshot, "previousDigest");
        if (!previous.hasOptional()) throw new IOException("BLOCKED: malformed source lineage");
        String previousDigest = null;
        if (previous.getOptional().hasValue()) {
            if (!previous.getOptional().getValue().hasText()) throw new IOException("BLOCKED: malformed previous digest");
            previousDigest = previous.getOptional().getValue().getText();
        }
        if (version < 1 || (version == 1 ? previousDigest != null : previousDigest == null || !previousDigest.matches("[0-9a-f]{64}")))
            throw new IOException("BLOCKED: source version mismatch");
        String fingerprint = IntakeLedger.text(snapshot, "fingerprint");
        if (!fingerprint.equals(SourceCatalogueDigest.digest(observation, version, previousDigest))
                || !fingerprint.equals(IntakeLedger.text(subject, "contentVersion"))
                || !IntakeLedger.text(snapshot, "evidenceDigest").equals(IntakeLedger.text(observation, "bodySha256")))
            throw new IOException("BLOCKED: source fingerprint mismatch");
        long number = IntakeLedger.number(observation, "number");
        String url = "https://github.com/" + SourceCatalogueCodec.REPOSITORY + (kind.equals("proposal") ? "/pull/" : "/issues/") + number;
        String title = IntakeLedger.text(observation, "title");
        if (number <= 0 || !url.equals(IntakeLedger.text(observation, "sourceUrl"))
                || title.isEmpty() || title.length() > 512
                || !IntakeLedger.text(observation, "bodySha256").matches("[0-9a-f]{64}")
                || time(observation, "updatedAt").isAfter(time(observation, "observedAt")))
            throw new IOException("BLOCKED: invalid source observation");
        var pin = value(snapshot, "pin");
        if (!pin.hasVariant() || !pin.getVariant().getValue().hasRecord()) throw new IOException("BLOCKED: source pin required");
        var fields = pin.getVariant().getValue().getRecord();
        switch (pin.getVariant().getConstructor()) {
            case "BlockedPin" -> {
                String reason = IntakeLedger.text(fields, "reason");
                if (reason.isEmpty() || reason.length() > 512) throw new IOException("BLOCKED: invalid blocked pin");
                return false;
            }
            case "ProposalPin" -> {
                if (!kind.equals("proposal") || !IntakeLedger.text(fields, "headCommit").matches("[0-9a-f]{40}"))
                    throw new IOException("BLOCKED: proposal pin mismatch");
                var files = value(fields, "files");
                if (!files.hasList() || files.getList().getElementsCount() == 0) throw new IOException("BLOCKED: empty proposal pin");
                var paths = new java.util.HashSet<String>();
                for (var file : files.getList().getElementsList()) {
                    if (!file.hasRecord()) throw new IOException("BLOCKED: malformed file pin");
                    String path = IntakeLedger.text(file.getRecord(), "path");
                    if (path.isEmpty() || path.length() > 1024 || !paths.add(path)
                            || !IntakeLedger.text(file.getRecord(), "blob").matches("[0-9a-f]{40}"))
                        throw new IOException("BLOCKED: invalid file pin");
                }
            }
            case "DeliveryPin" -> {
                if (!kind.equals("milestone") || !IntakeLedger.text(fields, "deliveryCommit").matches("[0-9a-f]{40}")
                        || !IntakeLedger.text(fields, "issueDigest").equals(IntakeLedger.text(snapshot, "evidenceDigest"))
                        || IntakeLedger.number(fields, "voteCommentId") <= 0
                        || time(fields, "voteCommentAt").isBefore(time(observation, "updatedAt")))
                    throw new IOException("BLOCKED: delivery pin mismatch");
            }
            default -> throw new IOException("BLOCKED: unknown source pin");
        }
        return true;
    }
}
