// SPDX-License-Identifier: Apache-2.0
package org.concordia.api;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

public final class Interfaces {
    private Interfaces() {}
    public record ExternalAction(String actionId, JsonNode authorizers, JsonNode snapshots, JsonNode meta) {}
    public record Timelock(JsonNode resolverId, String actionId, JsonNode executionTerms, JsonNode snapshots, JsonNode actionInput) {}
    public record PendingEffect(JsonNode resolverId, JsonNode targets, String expiresAt, JsonNode meta) {}
    public record Target(JsonNode id, JsonNode meta) {}
    public record Voting(JsonNode resolverId, List<String> mechanisms, JsonNode meta) {}
    public record VoteRecord(JsonNode decision, String requester, Reason reason, List<String> actionIds, JsonNode schedule, JsonNode timing, JsonNode votes, JsonNode targets, List<String> consumers, JsonNode meta) {}
    public record VotingRights(String idName, JsonNode weights, JsonNode actingParties, String validUntil, JsonNode meta) {}
    public record ActionConfirmation(JsonNode resolverId, String confirmer, String action, String expiresAt, JsonNode targets, JsonNode meta) {}
    public record ActionConfirmationRules(JsonNode resolverId, JsonNode threshold, JsonNode confirmationTimeout, JsonNode meta) {}
    public record Reason(String url, String body) {}
    public record BidProposal(JsonNode authorities, JsonNode auctionInfo, JsonNode terms, JsonNode rights, JsonNode meta) {}
    public record Bid(JsonNode auctionInfo, JsonNode terms, JsonNode schedule, JsonNode allocations, JsonNode rights, JsonNode meta) {}
    public record SingleLotQuotes(JsonNode quotes) {}
    public record Settlement(JsonNode authorities, JsonNode auctionInfo, JsonNode settlers, JsonNode cancellers, String opensAt, String cancelAfter, String expiresAt, JsonNode batches, JsonNode allocations, JsonNode meta) {}
    public record TradeProposal(JsonNode auctionInfo, JsonNode terms, JsonNode schedule, String acceptBefore, JsonNode rights, JsonNode meta) {}
    public record Contract(String contractId, Object view) {}
    public record Page(List<Contract> items, String snapshot, String nextCursor) {}

    public enum Kind {
        EXTERNAL_ACTION("governance", "external-actions", "cap-governance-execution-v1:Cap.Governance.ExecutionV1:ExternalAction", ExternalAction.class),
        TIMELOCK("governance", "timelocks", "cap-governance-execution-v1:Cap.Governance.ExecutionV1:Timelock", Timelock.class),
        PENDING_EFFECT("governance", "pending-effects", "cap-governance-execution-v1:Cap.Governance.ExecutionV1:PendingEffect", PendingEffect.class),
        TARGET("governance", "targets", "cap-governance-execution-v1:Cap.Governance.ExecutionV1:Target", Target.class),
        VOTING("governance", "voting", "cap-governance-voting-v1:Cap.Governance.VotingV1:Voting", Voting.class),
        VOTE_RECORD("governance", "vote-records", "cap-governance-vote-v1:Cap.Governance.VoteV1:VoteRecord", VoteRecord.class),
        VOTING_RIGHTS("governance", "voting-rights", "cap-governance-voting-rights-v1:Cap.Governance.VotingRightsV1:VotingRights", VotingRights.class),
        ACTION_CONFIRMATION("governance", "action-confirmations", "cap-governance-confirmation-v1:Cap.Governance.ConfirmationV1:ActionConfirmation", ActionConfirmation.class),
        ACTION_CONFIRMATION_RULES("governance", "action-confirmation-rules", "cap-governance-confirmation-v1:Cap.Governance.ConfirmationV1:ActionConfirmationRules", ActionConfirmationRules.class),
        BID_PROPOSAL("auctions", "bid-proposals", "cap-auctions-bid-v1:Cap.Auctions.BidV1:BidProposal", BidProposal.class),
        BID("auctions", "bids", "cap-auctions-bid-v1:Cap.Auctions.BidV1:Bid", Bid.class),
        SINGLE_LOT_QUOTES("auctions", "single-lot-quotes-bids", "cap-auctions-single-lot-quotes-v1:Cap.Auctions.SingleLotQuotesV1:SingleLotQuotesBid", SingleLotQuotes.class),
        SETTLEMENT("auctions", "settlements", "cap-auctions-settlement-v1:Cap.Auctions.SettlementV1:Settlement", Settlement.class),
        TRADE_PROPOSAL("auctions", "trade-proposals", "cap-auctions-trade-proposal-v1:Cap.Auctions.TradeProposalV1:TradeProposal", TradeProposal.class);
        public final String domain;
        public final String collection;
        public final String selector;
        public final Class<?> viewType;
        Kind(String domain, String collection, String selector, Class<?> viewType) {
            this.domain = domain; this.collection = collection; this.selector = selector; this.viewType = viewType;
        }
        public static Kind resolve(String domain, String collection) {
            return Arrays.stream(values()).filter(k -> k.domain.equals(domain) && k.collection.equals(collection)).findFirst()
                    .orElseThrow(jakarta.ws.rs.NotFoundException::new);
        }
    }
}
