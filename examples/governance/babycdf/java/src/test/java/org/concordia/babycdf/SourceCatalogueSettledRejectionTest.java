// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.zip.GZIPInputStream;

class SourceCatalogueSettledRejectionTest {
    @TempDir Path directory;
    Path journal;
    static final String PARTY=SourceCatalogueLedgerTest.PARTY, TIMEOUT="LOCAL_VERDICT_TIMEOUT(2,0): Rejected transaction due to a participant determined timeout";
    static final Instant RECORD=Instant.parse("2026-12-18T13:55:25.781480Z");

    static com.google.protobuf.Timestamp ts(Instant t) {
        return com.google.protobuf.Timestamp.newBuilder().setSeconds(t.getEpochSecond()).setNanos(t.getNano()).build();
    }
    static CommandCompletionServiceOuterClass.CompletionStreamResponse completion(String command,String user,String party,int code,String message,long offset,Instant record) {
        var c=CompletionOuterClass.Completion.newBuilder().setCommandId(command).setUserId(user).addActAs(party).setOffset(offset)
                .setSynchronizerTime(OffsetCheckpointOuterClass.SynchronizerTime.newBuilder().setSynchronizerId("sync").setRecordTime(ts(record)));
        if(code>=0) c.setStatus(com.google.rpc.Status.newBuilder().setCode(code).setMessage(message));
        return CommandCompletionServiceOuterClass.CompletionStreamResponse.newBuilder().setCompletion(c).build();
    }
    static CommandCompletionServiceOuterClass.CompletionStreamResponse checkpointAt(long offset,Instant observed) {
        return CommandCompletionServiceOuterClass.CompletionStreamResponse.newBuilder().setOffsetCheckpoint(
                OffsetCheckpointOuterClass.OffsetCheckpoint.newBuilder().setOffset(offset).addSynchronizerTimes(
                        OffsetCheckpointOuterClass.SynchronizerTime.newBuilder().setSynchronizerId("sync").setRecordTime(ts(observed)))).build();
    }

    static class Server extends SourceCatalogueLedgerTest.Server {
        List<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions=new ArrayList<>();
        CommandCompletionServiceOuterClass.CompletionStreamRequest completionRequest;
        @Override public Iterator<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions(
                CommandCompletionServiceOuterClass.CompletionStreamRequest r) {
            completionRequest=r;
            return completions.iterator();
        }
    }
    SourceCatalogueLedger adapter(Server server) throws Exception {
        var clock=new java.util.concurrent.atomic.AtomicLong();
        if(journal==null) journal=directory;
        return new SourceCatalogueLedger(PARTY,SourceCatalogueLedgerTest.PKG,"user",journal.toRealPath(),server)
                .proofWait(clock::get,millis->clock.addAndGet(millis*1000000),1000);
    }
    record Pending(Server server,String command,long begin) { }
    Pending timedOut(Duration observedAfter) throws Exception {
        journal=Files.createTempDirectory(directory,"journal");
        var server=new Server();
        var first=new JavaSourceIngestion(adapter(server),c->new JavaSourceIngestion.Page(List.of(),"",true),line->{});
        long begin;
        server.active.add(SourceCatalogueLedgerTest.created("initial","SourceCheckpoint",SourceCatalogueLedgerTest.checkpoint(0,"",false,0,"",0)));
        server.reject=true;begin=server.offset;
        assertThrows(JavaSourceIngestion.CatalogueUncertainException.class,first::cycle);
        server.reject=false;
        server.snapshots.put(begin,List.copyOf(server.active));
        String command;
        try(var names=Files.list(journal)) {command=names.map(p->p.getFileName().toString()).filter(n->n.endsWith(".intent"))
                .map(n->n.substring(0,n.length()-7)).findFirst().orElseThrow();}
        server.offset+=3;
        server.completions.add(completion(command,"user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,begin+1,RECORD));
        server.completions.add(checkpointAt(server.offset,RECORD.plus(observedAfter)));
        return new Pending(server,command,begin);
    }
    String receipt(String command) throws IOException {
        Path path=(journal==null?directory:journal).resolve(command+".receipt");
        return Files.exists(path)?Files.readString(path,StandardCharsets.US_ASCII):null;
    }

    @Test void provenRejectionIsTerminalWithoutResubmissionAndNextScanAdvances() throws Exception {
        var pending=timedOut(Duration.ofHours(25));var server=pending.server();
        assertEquals(1,server.sends);
        var restarted=adapter(server);
        assertEquals("initial",restarted.checkpoint().cid());
        assertEquals(1,server.sends);
        var terminal=receipt(pending.command());
        assertNotNull(terminal);
        assertTrue(terminal.startsWith("REJECTED|"));
        assertTrue(terminal.contains("|ABORTED|settled;begin="+pending.begin()+";end="+server.offset+";completion="+(pending.begin()+1)));
        assertTrue(terminal.contains(";error=LOCAL_VERDICT_TIMEOUT;"));
        assertTrue(terminal.endsWith(";active=initial"));
        assertEquals(pending.begin(),server.completionRequest.getBeginExclusive());
        assertEquals(List.of(PARTY),server.completionRequest.getPartiesList());
        assertEquals("user",server.completionRequest.getUserId());
        var logs=new ArrayList<String>();
        new JavaSourceIngestion(restarted,c->new JavaSourceIngestion.Page(List.of(SourceCatalogueCodecTest.sample()),"",true),logs::add).cycle();
        assertEquals(2,server.sends);
        assertNotEquals(pending.command(),server.last.getCommands().getCommandId());
        assertEquals("initial",server.last.getCommands().getCommands(0).getExercise().getContractId());
        assertEquals(1,restarted.checkpoint().generation());
        assertEquals(List.of("Milestone #7 added"),logs);
        assertEquals(terminal,receipt(pending.command()));
        assertEquals(2,server.sends);
    }
    @Test void inProcessEngineReleasesSettledBatchAndRebuildsFromActiveCheckpoint() throws Exception {
        var server=new Server();
        server.active.add(SourceCatalogueLedgerTest.created("initial","SourceCheckpoint",SourceCatalogueLedgerTest.checkpoint(0,"",false,0,"",0)));
        var ledger=adapter(server);
        var engine=new JavaSourceIngestion(ledger,c->new JavaSourceIngestion.Page(List.of(),"",true),line->{});
        long begin=server.offset;server.reject=true;
        assertThrows(JavaSourceIngestion.CatalogueUncertainException.class,engine::cycle);
        server.reject=false;server.snapshots.put(begin,List.copyOf(server.active));server.offset+=2;
        String command=server.last.getCommands().getCommandId();
        server.completions.add(completion(command,"user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,begin+1,RECORD));
        server.completions.add(checkpointAt(server.offset,RECORD.plus(Duration.ofDays(2))));
        engine.cycle();
        assertEquals(1,server.sends);
        engine.cycle();
        assertEquals(2,server.sends);
        assertNotEquals(command,server.last.getCommands().getCommandId());
        assertEquals(1,ledger.checkpoint().generation());
    }
    @Test void foundTransactionStillConfirmsAsBefore() throws Exception {
        var server=new Server();var ledger=adapter(server);var cp=ledger.checkpoint();server.lose=true;
        var batch=new JavaSourceIngestion.Batch(cp,new JavaSourceIngestion.Page(List.of(),"",true),"babycdf-source-v2-"+"0".repeat(63)+"1");
        assertThrows(IOException.class,()->ledger.commit(batch));
        server.lose=false;
        server.completions.add(completion(batch.commandId(),"user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,server.offset,RECORD));
        server.completions.add(checkpointAt(server.offset,RECORD.plus(Duration.ofDays(2))));
        assertEquals(1,adapter(server).checkpoint().generation());
        assertTrue(receipt(batch.commandId()).startsWith("CONFIRMED|"));
        assertTrue(ledger.proof(batch).isPresent());
        assertNull(server.completionRequest);
        assertEquals(2,server.sends);
    }
    void assertStillBlocked(Pending pending) throws Exception {
        int sends=pending.server().sends;
        assertThrows(JavaSourceIngestion.CatalogueUncertainException.class,()->adapter(pending.server()).checkpoint());
        assertNull(receipt(pending.command()));
        assertEquals(sends,pending.server().sends);
    }
    @Test void archivedCheckpointWithoutTransactionStaysUncertain() throws Exception {
        var pending=timedOut(Duration.ofHours(25));var server=pending.server();
        server.active.clear();
        server.active.add(SourceCatalogueLedgerTest.created("other-writer","SourceCheckpoint",SourceCatalogueLedgerTest.checkpoint(1,"",false,1,"",0)));
        assertStillBlocked(pending);
    }
    @Test void openDeduplicationWindowStaysUncertain() throws Exception {
        assertStillBlocked(timedOut(Duration.ofHours(23)));
        assertStillBlocked(timedOut(Duration.ofDays(1)));
    }
    @Test void onlyAllowlistedTimeoutErrorSettles() throws Exception {
        for(var message:List.of("NOT_SEQUENCED_TIMEOUT(2,0): not sequenced","MEDIATOR_SAYS_TX_TIMED_OUT(2,0): timed out",
                "LOCAL_VERDICT_LEDGER_TIME_OUT_OF_BOUND(2,0): out of bound","local_verdict_timeout(2,0): lower","LOCAL_VERDICT_TIMEOUT: no parenthesis")) {
            var pending=timedOut(Duration.ofHours(25));
            pending.server().completions.set(0,completion(pending.command(),"user",PARTY,io.grpc.Status.Code.ABORTED.value(),message,pending.begin()+1,RECORD));
            assertStillBlocked(pending);
        }
        var wrongCode=timedOut(Duration.ofHours(25));
        wrongCode.server().completions.set(0,completion(wrongCode.command(),"user",PARTY,io.grpc.Status.Code.UNAVAILABLE.value(),TIMEOUT,wrongCode.begin()+1,RECORD));
        assertStillBlocked(wrongCode);
    }
    @Test void intentDeduplicationShorterThanSubmittedConstantStaysUncertain() throws Exception {
        for(var shorter:List.of(com.google.protobuf.Duration.newBuilder().setSeconds(86399).build(),com.google.protobuf.Duration.newBuilder().setSeconds(3600).build())) {
            var pending=timedOut(Duration.ofDays(2));
            Path path=journal.resolve(pending.command()+".intent");
            byte[] bytes=Files.readAllBytes(path);
            var request=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(Arrays.copyOfRange(bytes,8,bytes.length));
            assertEquals(86400,request.getCommands().getDeduplicationDuration().getSeconds());
            var changed=request.toBuilder().setCommands(request.getCommands().toBuilder().setDeduplicationDuration(shorter)).build();
            Files.delete(path);
            Files.write(path,java.nio.ByteBuffer.allocate(8+changed.getSerializedSize()).putLong(pending.begin()).put(changed.toByteArray()).array());
            assertStillBlocked(pending);
        }
    }
    @Test void completionStreamBeyondEventBoundStaysUncertain() throws Exception {
        var pending=timedOut(Duration.ofHours(25));
        var unrelated=new ArrayList<CommandCompletionServiceOuterClass.CompletionStreamResponse>();
        for(int i=0;i<10001;i++) unrelated.add(completion("babycdf-source-v2-"+"e".repeat(64),"user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,pending.begin()+1,RECORD));
        pending.server().completions.addAll(0,unrelated);
        assertStillBlocked(pending);
    }
    @Test void completionStreamIsCancelledAfterReading() throws Exception {
        var pending=timedOut(Duration.ofHours(25));
        var contexts=new ArrayList<io.grpc.Context>();
        var server=new Server() {
            @Override public Iterator<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions(
                    CommandCompletionServiceOuterClass.CompletionStreamRequest r) {
                contexts.add(io.grpc.Context.current());
                return pending.server().completions.iterator();
            }
        };
        server.active.addAll(pending.server().active);server.snapshots.putAll(pending.server().snapshots);server.offset=pending.server().offset;
        assertEquals("initial",adapter(server).checkpoint().cid());
        assertEquals(1,contexts.size());
        assertTrue(contexts.getFirst().isCancelled());
        assertFalse(io.grpc.Context.current().isCancelled());
    }
    @Test void lateLandingOfSettledBatchIsFollowedFromTheLedger() throws Exception {
        var pending=timedOut(Duration.ofHours(25));var server=pending.server();
        assertEquals("initial",adapter(server).checkpoint().cid());
        assertTrue(receipt(pending.command()).contains("|settled;"));
        var late=SourceCatalogueLedgerTest.created("late-landed","SourceCheckpoint",SourceCatalogueLedgerTest.checkpoint(1,"",false,1,SourceObservation.hash("(\"\",[])"),0));
        server.active.clear();server.active.add(late);server.offset+=1;server.snapshots.put(server.offset,List.copyOf(server.active));
        var followed=adapter(server);
        new JavaSourceIngestion(followed,c->new JavaSourceIngestion.Page(List.of(),"",true),line->{}).cycle();
        assertEquals(2,server.sends);
        assertEquals("late-landed",server.last.getCommands().getCommands(0).getExercise().getContractId());
        assertEquals(2,followed.checkpoint().generation());
    }
    @Test void rebuiltBatchRacingALateLandingFailsWithoutSettling() throws Exception {
        for(var failure:List.of(io.grpc.Status.NOT_FOUND.withDescription("CONTRACT_NOT_FOUND(11,0): consumed"),
                io.grpc.Status.ABORTED.withDescription("LOCAL_VERDICT_LOCKED_CONTRACTS(2,0): locked"))) {
            journal=null;
            var pending=timedOut(Duration.ofHours(25));var server=pending.server();
            assertEquals("initial",adapter(server).checkpoint().cid());
            var late=SourceCatalogueLedgerTest.created("late-landed","SourceCheckpoint",SourceCatalogueLedgerTest.checkpoint(1,"",false,1,SourceObservation.hash("(\"\",[])"),0));
            var racing=new Server() {
                @Override public TransactionOuterClass.Transaction submit(CommandServiceOuterClass.SubmitAndWaitForTransactionRequest r) {
                    sends++;last=r;snapshots.put(offset,List.copyOf(active));active.clear();active.add(late);offset++;snapshots.put(offset,List.copyOf(active));
                    throw failure.asRuntimeException();
                }
            };
            racing.active.addAll(server.active);racing.snapshots.putAll(server.snapshots);racing.offset=server.offset;
            racing.completions.addAll(server.completions);
            racing.completions.add(completion("babycdf-source-v2-"+"7".repeat(63)+"0","user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,racing.offset+1,RECORD));
            racing.completions.add(checkpointAt(racing.offset+1,RECORD.plus(Duration.ofDays(2))));
            var stale=new JavaSourceIngestion.Batch(new JavaSourceIngestion.Checkpoint("initial",0,"",false),
                    new JavaSourceIngestion.Page(List.of(),"",true),"babycdf-source-v2-"+"7".repeat(63)+"0");
            var racingLedger=adapter(racing);
            assertThrows(IOException.class,()->racingLedger.commit(stale));
            assertEquals(1,racing.sends);
            assertEquals("initial",racing.last.getCommands().getCommands(0).getExercise().getContractId());
            assertFalse(racingLedger.settledRejection(stale));
            String terminal=receipt(stale.commandId());
            assertTrue(terminal==null || terminal.endsWith("|NOT_FOUND|-"));
            assertThrows(IOException.class,()->adapter(racing).checkpoint());
            assertEquals(1,racing.sends);
        }
    }
    @Test void chainedSettlementsDeriveFreshIdsWithoutResendingAny() throws Exception {
        var server=new Server();
        server.active.add(SourceCatalogueLedgerTest.created("initial","SourceCheckpoint",SourceCatalogueLedgerTest.checkpoint(0,"",false,0,"",0)));
        var commands=new ArrayList<String>();
        for(int round=0;round<2;round++) {
            var engine=new JavaSourceIngestion(adapter(server),c->new JavaSourceIngestion.Page(List.of(),"",true),line->{});
            long begin=server.offset;server.reject=true;
            assertThrows(JavaSourceIngestion.CatalogueUncertainException.class,engine::cycle);
            server.reject=false;server.snapshots.put(begin,List.copyOf(server.active));server.offset+=2;
            String command=server.last.getCommands().getCommandId();
            assertFalse(commands.contains(command));commands.add(command);
            server.completions.add(completion(command,"user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,begin+1,RECORD));
            server.completions.add(checkpointAt(server.offset,RECORD.plus(Duration.ofDays(2))));
            assertEquals("initial",adapter(server).checkpoint().cid());
            assertTrue(receipt(command).contains("|settled;"));
        }
        new JavaSourceIngestion(adapter(server),c->new JavaSourceIngestion.Page(List.of(),"",true),line->{}).cycle();
        assertEquals(3,server.sends);
        assertFalse(commands.contains(server.last.getCommands().getCommandId()));
        assertEquals(1,adapter(server).checkpoint().generation());
    }
    @Test void settledIdsAreBoundedAtSixteenPerCheckpointAndPage() throws Exception {
        for(int settled:List.of(15,16)) {
            var asked=new ArrayList<String>();
            var committed=new ArrayList<JavaSourceIngestion.Batch>();
            var fake=new JavaSourceIngestion.Ledger() {
                public JavaSourceIngestion.Checkpoint checkpoint() {return new JavaSourceIngestion.Checkpoint("cid",0,"",false);}
                public Map<Long,JavaSourceIngestion.Stored> items(Set<Long> numbers) {return Map.of();}
                public void commit(JavaSourceIngestion.Batch batch) {committed.add(batch);}
                public Optional<JavaSourceIngestion.Proof> proof(JavaSourceIngestion.Batch batch) {return Optional.of(new JavaSourceIngestion.Proof(batch));}
                @Override public boolean settledRejection(JavaSourceIngestion.Batch batch) {
                    asked.add(batch.commandId());return asked.size()<=settled;
                }
            };
            var engine=new JavaSourceIngestion(fake,c->new JavaSourceIngestion.Page(List.of(),"",true),line->{});
            if(settled==16) {
                var failure=assertThrows(IOException.class,engine::cycle);
                assertTrue(failure.getMessage().contains("settled source rejection bound exceeded"));
                assertEquals(16,asked.size());assertTrue(committed.isEmpty());
            } else {
                engine.cycle();
                assertEquals(16,asked.size());assertEquals(1,committed.size());
                assertEquals(asked.getLast(),committed.getFirst().commandId());
            }
            assertEquals(asked.size(),new HashSet<>(asked).size());
        }
    }
    @Test void unattestableTransactionForTheCommandStaysUncertain() throws Exception {
        var pending=timedOut(Duration.ofHours(25));var server=pending.server();
        server.history.add(TransactionOuterClass.Transaction.newBuilder().setCommandId(pending.command())
                .setUpdateId("unattested").setOffset(pending.begin()+2).build());
        assertStillBlocked(pending);
    }
    @Test void ledgerEndNotPastBeginStaysUncertain() throws Exception {
        var pending=timedOut(Duration.ofHours(25));var server=pending.server();
        server.offset=pending.begin();
        server.completions.set(1,checkpointAt(server.offset,RECORD.plus(Duration.ofHours(25))));
        assertStillBlocked(pending);
    }
    @Test void incompleteOrAmbiguousCompletionEvidenceStaysUncertain() throws Exception {
        var noCheckpoint=timedOut(Duration.ofHours(25));noCheckpoint.server().completions.remove(1);
        assertStillBlocked(noCheckpoint);
        var shortCheckpoint=timedOut(Duration.ofHours(25));
        shortCheckpoint.server().completions.set(1,checkpointAt(shortCheckpoint.server().offset-1,RECORD.plus(Duration.ofHours(25))));
        assertStillBlocked(shortCheckpoint);
        var noCompletion=timedOut(Duration.ofHours(25));noCompletion.server().completions.removeFirst();
        assertStillBlocked(noCompletion);
        var success=timedOut(Duration.ofHours(25));
        success.server().completions.set(0,completion(success.command(),"user",PARTY,-1,"",success.begin()+1,RECORD));
        assertStillBlocked(success);
        var duplicate=timedOut(Duration.ofHours(25));
        duplicate.server().completions.add(1,completion(duplicate.command(),"user",PARTY,io.grpc.Status.Code.ALREADY_EXISTS.value(),
                "SUBMISSION_ALREADY_IN_FLIGHT(10,0): in flight",duplicate.begin()+2,RECORD));
        assertStillBlocked(duplicate);
        var inFlight=timedOut(Duration.ofHours(25));
        inFlight.server().completions.set(0,completion(inFlight.command(),"user",PARTY,io.grpc.Status.Code.ABORTED.value(),
                "SUBMISSION_ALREADY_IN_FLIGHT(2,0): in flight",inFlight.begin()+1,RECORD));
        assertStillBlocked(inFlight);
        var alreadyExists=timedOut(Duration.ofHours(25));
        alreadyExists.server().completions.set(0,completion(alreadyExists.command(),"user",PARTY,io.grpc.Status.Code.ALREADY_EXISTS.value(),TIMEOUT,alreadyExists.begin()+1,RECORD));
        assertStillBlocked(alreadyExists);
        var outside=timedOut(Duration.ofHours(25));
        outside.server().completions.set(0,completion(outside.command(),"user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,outside.server().offset+1,RECORD));
        assertStillBlocked(outside);
        var twice=timedOut(Duration.ofHours(25));
        twice.server().completions.add(1,completion(twice.command(),"user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,twice.begin()+2,RECORD));
        assertStillBlocked(twice);
        var foreign=timedOut(Duration.ofHours(25));
        foreign.server().completions.set(0,completion(foreign.command(),"other-user",PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,foreign.begin()+1,RECORD));
        assertStillBlocked(foreign);
        var unavailable=timedOut(Duration.ofHours(25));
        var server=new Server() {
            @Override public Iterator<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions(
                    CommandCompletionServiceOuterClass.CompletionStreamRequest r) {throw io.grpc.Status.UNAVAILABLE.asRuntimeException();}
        };
        server.active.addAll(unavailable.server().active);server.snapshots.putAll(unavailable.server().snapshots);server.offset=unavailable.server().offset;
        assertThrows(JavaSourceIngestion.CatalogueUncertainException.class,()->adapter(server).checkpoint());
        assertNull(receipt(unavailable.command()));
        assertEquals(0,server.sends);
    }
    @Test void settledReceiptIsBoundToIntentBytes() throws Exception {
        var pending=timedOut(Duration.ofHours(25));
        adapter(pending.server()).checkpoint();
        var path=journal.resolve(pending.command()+".receipt");
        String terminal=Files.readString(path,StandardCharsets.US_ASCII);
        Files.delete(path);
        Files.writeString(path,terminal.replaceFirst("\\|[0-9a-f]{64}\\|","|"+"0".repeat(64)+"|"));
        assertThrows(IOException.class,()->adapter(pending.server()).checkpoint());
    }

    static final String REAL_PKG="a658223856a6822f0cf80c60f2606ada55d7c771b09106a86e002e5173593abc";
    static final String REAL_PARTY="demo-opener-d4d95138::1220f281a592a7c2e92affa2ad625662bb96dfd7fa7f5c960108c0778afad8fb5265";
    static final String REAL_USER="babycdf-agent-intake";
    static final String COMMIT="babycdf-source-v2-6184e4b0eb10464211ec734e6fae9cd6f63a7d8b2c53d4a8a50cae6d384c7458";
    static final String CREATE="babycdf-source-v2-04dee3307cb18da3ea186ebec272a0d1d5eea1fde1e07b5ae9400936808f2488";
    static final String CONSUMED="00b603780e7f46242aaa42230d10ee9e8e346f9da81ad3139336577a0cbfbee0a5ca121220cb2034e2413fa8db1dd1d887f612da5a548bc5b922aff3e2f79f9180d09f6662";
    static Map<String,byte[]> realIntents() throws IOException {
        var result=new LinkedHashMap<String,byte[]>();
        try(var input=new DataInputStream(new GZIPInputStream(SourceCatalogueSettledRejectionTest.class.getResourceAsStream("/source-catalogue/intake-stopped-20261218.bin.gz")))) {
            int count=input.readInt();assertEquals(2,count);
            for(int i=0;i<count;i++) {
                String name=input.readUTF();int length=input.readInt();assertTrue(length>0 && length<4096);
                result.put(name,input.readNBytes(length));
            }
            assertEquals(-1,input.read());
        }
        return result;
    }
    static class RealLedger implements SourceCatalogueLedger.Rpc {
        long end=10500;int sends;boolean archived;
        List<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions=new ArrayList<>();
        EventOuterClass.CreatedEvent checkpoint(String cid,long generation) {
            var id=IntakeLedger.id(REAL_PKG,MODULE,"SourceCheckpoint");
            var record=record("opener",ValueOuterClass.Value.newBuilder().setParty(REAL_PARTY).build(),"repo",text(REPOSITORY),
                    "schema",text(SourceObservationCanonical.SCHEME),"highWater",integer(0),"generation",integer(generation),
                    "phase",constructor("FullSweep"),"pageToken",text("full-v1:pulls:3:0:"),"inProgress",bool(true),
                    "completedFullGeneration",integer(76),"overlapsSinceFull",integer(0),"scanFingerprint",text("")).getRecord();
            return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid).setTemplateId(id).setCreateArguments(record)
                    .addSignatories(REAL_PARTY).addWitnessParties(REAL_PARTY).build();
        }
        public long end() {return end;}
        public Iterator<StateServiceOuterClass.GetActiveContractsResponse> active(StateServiceOuterClass.GetActiveContractsRequest r) {
            String entity=r.getEventFormat().getFiltersByPartyOrThrow(REAL_PARTY).getCumulative(0).getTemplateFilter().getTemplateId().getEntityName();
            if(!entity.equals("SourceCheckpoint")) return Collections.emptyIterator();
            var event=archived && r.getActiveAtOffset()>10415?checkpoint("later-checkpoint",78):checkpoint(CONSUMED,77);
            return List.of(StateServiceOuterClass.GetActiveContractsResponse.newBuilder().setActiveContract(
                    StateServiceOuterClass.ActiveContract.newBuilder().setCreatedEvent(event)).build()).iterator();
        }
        public TransactionOuterClass.Transaction submit(CommandServiceOuterClass.SubmitAndWaitForTransactionRequest r) {sends++;throw new AssertionError("no submission");}
        public Iterator<UpdateServiceOuterClass.GetUpdatesResponse> updates(UpdateServiceOuterClass.GetUpdatesRequest r) {
            assertEquals(10415,r.getBeginExclusive());assertEquals(end,r.getEndInclusive());
            return Collections.emptyIterator();
        }
        @Override public Iterator<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions(CommandCompletionServiceOuterClass.CompletionStreamRequest r) {
            assertEquals(10415,r.getBeginExclusive());assertEquals(REAL_USER,r.getUserId());
            return completions.iterator();
        }
    }
    SourceCatalogueLedger real(RealLedger rpc) throws Exception {
        for(var intent:realIntents().entrySet()) {
            Path path=directory.resolve(intent.getKey());
            if(!Files.exists(path)) Files.write(path,intent.getValue());
        }
        var clock=new java.util.concurrent.atomic.AtomicLong();
        return new SourceCatalogueLedger(REAL_PARTY,REAL_PKG,REAL_USER,directory.toRealPath(),rpc)
                .proofWait(clock::get,millis->clock.addAndGet(millis*1000000),1000);
    }
    @Test void realIntentBytesDecodeToTheStoppedIntakeCommands() throws Exception {
        var intents=realIntents();
        assertEquals(Set.of(COMMIT+".intent",CREATE+".intent"),intents.keySet());
        var commit=intents.get(COMMIT+".intent");
        assertEquals(10415,java.nio.ByteBuffer.wrap(commit).getLong());
        var commands=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(Arrays.copyOfRange(commit,8,commit.length)).getCommands();
        assertEquals(COMMIT,commands.getCommandId());
        assertEquals(86400,commands.getDeduplicationDuration().getSeconds());
        assertTrue(commands.getSubmissionId().isEmpty());
        assertFalse(commands.hasMinLedgerTimeAbs() || commands.hasMinLedgerTimeRel());
        var exercise=commands.getCommands(0).getExercise();
        assertEquals("CommitBatch",exercise.getChoice());assertEquals(CONSUMED,exercise.getContractId());
        var args=exercise.getChoiceArgument().getRecord();
        assertEquals(0,IntakeLedger.field(args,"items").getList().getElementsCount());
        assertEquals("full-v1:pulls:4:0:",IntakeLedger.text(args,"nextToken"));
        assertFalse(IntakeLedger.field(args,"complete").getBool());
        assertEquals(COMMIT,"babycdf-source-v2-"+SourceObservation.hash(CONSUMED+"|77|full-v1:pulls:4:0:|false"));
        var create=intents.get(CREATE+".intent");
        assertEquals(194,java.nio.ByteBuffer.wrap(create).getLong());
        var created=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(Arrays.copyOfRange(create,8,create.length)).getCommands();
        assertTrue(created.getCommands(0).hasCreate());
        assertEquals(CREATE,"babycdf-source-v2-"+SourceObservation.hash("create|"+REAL_PKG+"|"+REAL_PARTY+"|"+REPOSITORY));
    }
    @Test void realTimedOutBatchStaysPendingWhileItsDeduplicationWindowIsOpen() throws Exception {
        var rpc=new RealLedger();
        rpc.completions.add(completion(COMMIT,REAL_USER,REAL_PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,10416,RECORD));
        rpc.completions.add(checkpointAt(rpc.end,Instant.parse("2026-12-19T03:47:00Z")));
        var ledger=real(rpc);
        var failure=assertThrows(JavaSourceIngestion.CatalogueUncertainException.class,ledger::checkpoint);
        assertTrue(failure.getMessage().contains("pending source command requires transaction proof"));
        assertNull(receipt(COMMIT));assertNull(receipt(CREATE));assertEquals(0,rpc.sends);
    }
    @Test void realTimedOutBatchSettlesOnceTheWindowHasExpiredAndCreateIntentStaysUnresolved() throws Exception {
        var rpc=new RealLedger();
        rpc.completions.add(completion(COMMIT,REAL_USER,REAL_PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,10416,RECORD));
        rpc.completions.add(checkpointAt(rpc.end,RECORD.plus(Duration.ofDays(1)).plusSeconds(60)));
        var ledger=real(rpc);
        assertEquals(CONSUMED,ledger.checkpoint().cid());
        var terminal=receipt(COMMIT);
        assertTrue(terminal.startsWith("REJECTED|"+SourceObservation.hash(Base64.getEncoder().encodeToString(realIntents().get(COMMIT+".intent")))+"|ABORTED|settled;begin=10415;end=10500;completion=10416;checkpoint=10500;error=LOCAL_VERDICT_TIMEOUT;"));
        assertTrue(terminal.endsWith(";active="+CONSUMED));
        assertNull(receipt(CREATE));
        var createBatch=new JavaSourceIngestion.Batch(new JavaSourceIngestion.Checkpoint(CONSUMED,77,"",false),new JavaSourceIngestion.Page(List.of(),"",true),CREATE);
        assertFalse(ledger.settledRejection(createBatch));
        assertEquals(0,rpc.sends);
    }
    @Test void realTimedOutBatchStaysPendingWhenTheCheckpointWasConsumed() throws Exception {
        var rpc=new RealLedger();rpc.archived=true;
        rpc.completions.add(completion(COMMIT,REAL_USER,REAL_PARTY,io.grpc.Status.Code.ABORTED.value(),TIMEOUT,10416,RECORD));
        rpc.completions.add(checkpointAt(rpc.end,RECORD.plus(Duration.ofDays(2))));
        assertThrows(JavaSourceIngestion.CatalogueUncertainException.class,real(rpc)::checkpoint);
        assertNull(receipt(COMMIT));assertEquals(0,rpc.sends);
    }
}
