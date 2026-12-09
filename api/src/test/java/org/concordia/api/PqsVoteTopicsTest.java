// SPDX-License-Identifier: Apache-2.0
package org.concordia.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import javax.sql.DataSource;
import java.sql.*;
import static org.concordia.api.Interfaces.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class PqsVoteTopicsTest {
    PqsInterfaces client;
    Connection connection;
    PreparedStatement statement;
    ResultSet rows;
    static String fixture(Kind k) {
        return switch(k) {
            case EXTERNAL_ACTION -> "{\"actionId\":\"action\",\"authorizers\":[[\"party\"]],\"snapshots\":[],\"meta\":{}}";
            case TIMELOCK -> "{\"resolverId\":{},\"actionId\":\"action\",\"executionTerms\":{},\"snapshots\":[],\"actionInput\":null}";
            case PENDING_EFFECT -> "{\"resolverId\":{},\"targets\":[],\"expiresAt\":null,\"meta\":{}}";
            case TARGET -> "{\"id\":{\"authorities\":[\"party\"],\"name\":\"key\"},\"meta\":{}}";
            case VOTING -> "{\"resolverId\":{},\"mechanisms\":[\"m\"],\"meta\":{}}";
            case VOTE_RECORD -> "{\"decision\":"+VoteTopicResourceTest.resolution()+",\"requester\":\"owner\",\"reason\":{\"url\":\"u\",\"body\":\"b\"},\"actionIds\":[\"action\"],\"schedule\":{},\"timing\":{},\"votes\":[],\"targets\":[],\"consumers\":[],\"meta\":{}}";
            case VOTING_RIGHTS -> "{\"idName\":\"key\",\"weights\":[],\"actingParties\":[],\"validUntil\":null,\"meta\":{}}";
            case ACTION_CONFIRMATION -> "{\"resolverId\":{},\"confirmer\":\"owner\",\"action\":\"action\",\"expiresAt\":\"2026-12-01T00:00:00Z\",\"targets\":[],\"meta\":{}}";
            case ACTION_CONFIRMATION_RULES -> "{\"resolverId\":{},\"threshold\":{\"numerator\":\"2\",\"denominator\":\"3\"},\"confirmationTimeout\":\"1000000\",\"meta\":{}}";
            case BID_PROPOSAL -> "{\"authorities\":[],\"auctionInfo\":null,\"terms\":{},\"rights\":[],\"meta\":{}}";
            case BID -> "{\"auctionInfo\":{},\"terms\":{},\"schedule\":{},\"allocations\":[],\"rights\":[],\"meta\":{}}";
            case SINGLE_LOT_QUOTES -> "{\"quotes\":[]}";
            case SETTLEMENT -> "{\"authorities\":[],\"auctionInfo\":{},\"settlers\":[],\"cancellers\":[],\"opensAt\":\"2026-12-01T00:00:00Z\",\"cancelAfter\":\"2026-12-01T00:00:00Z\",\"expiresAt\":null,\"batches\":[],\"allocations\":[],\"meta\":{}}";
            case TRADE_PROPOSAL -> "{\"auctionInfo\":{},\"terms\":{},\"schedule\":{},\"acceptBefore\":\"2026-12-01T00:00:00Z\",\"rights\":[],\"meta\":{}}";
        };
    }
    @BeforeEach void setup() throws Exception {
        client = new PqsInterfaces(); client.mapper = new ObjectMapper(); client.dataSource = mock(DataSource.class);
        connection = mock(Connection.class); statement = mock(PreparedStatement.class); rows = mock(ResultSet.class);
        when(client.dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement); when(statement.executeQuery()).thenReturn(rows);
    }
    @Test void allSelectorsAndEveryViewField() throws Exception {
        String[] expected = {"cap-governance-execution-v1:Cap.Governance.ExecutionV1:ExternalAction","cap-governance-execution-v1:Cap.Governance.ExecutionV1:Timelock","cap-governance-execution-v1:Cap.Governance.ExecutionV1:PendingEffect","cap-governance-execution-v1:Cap.Governance.ExecutionV1:Target","cap-governance-voting-v1:Cap.Governance.VotingV1:Voting","cap-governance-vote-v1:Cap.Governance.VoteV1:VoteRecord","cap-governance-voting-rights-v1:Cap.Governance.VotingRightsV1:VotingRights","cap-governance-confirmation-v1:Cap.Governance.ConfirmationV1:ActionConfirmation","cap-governance-confirmation-v1:Cap.Governance.ConfirmationV1:ActionConfirmationRules","cap-auctions-bid-v1:Cap.Auctions.BidV1:BidProposal","cap-auctions-bid-v1:Cap.Auctions.BidV1:Bid","cap-auctions-single-lot-quotes-v1:Cap.Auctions.SingleLotQuotesV1:SingleLotQuotesBid","cap-auctions-settlement-v1:Cap.Auctions.SettlementV1:Settlement","cap-auctions-trade-proposal-v1:Cap.Auctions.TradeProposalV1:TradeProposal"};
        for (Kind k : Kind.values()) {
            clearInvocations(statement);
            when(rows.next()).thenReturn(true,false); when(rows.getString("contract_id")).thenReturn("id"); when(rows.getString("payload")).thenReturn(fixture(k));
            var result = client.list(k,5000000000L,"' OR true --",21,null);
            assertEquals(expected[k.ordinal()],k.selector);
            assertEquals(client.mapper.readTree(fixture(k)),client.mapper.valueToTree(result.getFirst().view()));
            verify(statement).setString(1,expected[k.ordinal()]); verify(statement).setLong(2,5000000000L);
            verify(statement).setString(3,"' OR true --"); verify(statement).setString(4,"' OR true --"); verify(statement).setInt(7,21);
        }
    }
    @Test void fullResolutionBindingAndDetail() throws Exception {
        client.list(Kind.VOTE_RECORD,42,null,21,VoteTopicResourceTest.resolution().toString());
        verify(statement).setString(5,VoteTopicResourceTest.resolution().toString());
        verify(statement).setString(6,VoteTopicResourceTest.resolution().toString());
        assertTrue(PqsInterfaces.LIST.contains("payload -> 'decision' = ?::jsonb"));
        assertTrue(client.find(Kind.BID,42,"opaque").isEmpty()); verify(statement).setString(3,"opaque");
    }
    @Test void snapshot() throws Exception {
        when(rows.next()).thenReturn(true); when(rows.getLong(1)).thenReturn(5000000000L);
        assertEquals(5000000000L,client.latest()); client.validate(5000000000L);
        verify(connection).prepareStatement("select set_latest(latest_offset())"); verify(statement).setLong(1,5000000000L);
    }
    @Test void unavailable() throws Exception {
        when(client.dataSource.getConnection()).thenThrow(new SQLException());
        assertThrows(PqsInterfaces.Unavailable.class,client::latest);
        assertThrows(PqsInterfaces.Unavailable.class,()->client.validate(42));
        assertThrows(PqsInterfaces.Unavailable.class,()->client.list(Kind.EXTERNAL_ACTION,42,null,21,null));
    }
}
