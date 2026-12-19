// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.IOException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/** Explicit loopback catalogue writer used by the integrated Intake sweep worker. */
public final class SourceCatalogueLedger implements JavaSourceIngestion.Ledger, AutoCloseable {
    interface Rpc {
        long end() throws IOException;
        Iterator<StateServiceOuterClass.GetActiveContractsResponse> active(StateServiceOuterClass.GetActiveContractsRequest request) throws IOException;
        TransactionOuterClass.Transaction submit(CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request) throws IOException;
        Iterator<UpdateServiceOuterClass.GetUpdatesResponse> updates(UpdateServiceOuterClass.GetUpdatesRequest request) throws IOException;
        default Iterator<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions(
                CommandCompletionServiceOuterClass.CompletionStreamRequest request) throws IOException {
            return Collections.emptyIterator();
        }
    }
    private final String party,pkg,user;
    TransactionOuterClass.Transaction submitScoped(
            CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request) throws IOException {
        return rpc.submit(request);
    }
    Rpc workerRpc() { return rpc; }
    private String credentialPackage;
    public SourceCatalogueLedger(int port,String opener,String implPackage,String demoPackage,String user,Path journal) {
        this(opener,demoPackage,user,journal,connectExplicit(port,implPackage));
        credentialPackage=implPackage;
    }
    private static ManagedChannel connectExplicit(int port,String implPackage) {
        if(implPackage==null || !implPackage.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("explicit credential package required");
        return connect(port);
    }
    private final Path journal;
    private final Rpc rpc;
    private final ManagedChannel channel;
    private java.util.function.LongSupplier proofClock=System::nanoTime;
    private Intake.Pause proofPause=Thread::sleep;
    private long proofWaitMillis=30000;
    SourceCatalogueLedger proofWait(java.util.function.LongSupplier clock,Intake.Pause pause,long millis) {
        if(millis<1 || millis>60000) throw new IllegalArgumentException("invalid source proof wait");
        proofClock=Objects.requireNonNull(clock);proofPause=Objects.requireNonNull(pause);proofWaitMillis=millis;
        return this;
    }
    private static final int MAX_EVENTS=10000, MAX_BYTES=20_000_000;
    private static final long DEDUPLICATION_SECONDS=86400;
    private static final Set<String> SETTLED_ERRORS=Set.of("LOCAL_VERDICT_TIMEOUT");
    record State(String cid,ValueOuterClass.Record record,long high,long generation,String phase,String token,
                 boolean progress,long full,long overlaps,String fingerprint) {
        JavaSourceIngestion.Checkpoint checkpoint() {return new JavaSourceIngestion.Checkpoint(cid,generation,token,progress);}
    }
    private static ManagedChannel connect(int port) {
        if(port<1 || port>65535) throw new IllegalArgumentException("invalid catalogue port");
        return NettyChannelBuilder.forAddress("127.0.0.1",port).usePlaintext().maxInboundMessageSize(MAX_BYTES).build();
    }
    private SourceCatalogueLedger(String party,String pkg,String user,Path journal,ManagedChannel channel) {
        this(party,pkg,user,journal,new Rpc() {
            public long end() {return StateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15,TimeUnit.SECONDS)
                    .getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest.getDefaultInstance()).getOffset();}
            public Iterator<StateServiceOuterClass.GetActiveContractsResponse> active(StateServiceOuterClass.GetActiveContractsRequest r) {
                return StateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15,TimeUnit.SECONDS).getActiveContracts(r);}
            public TransactionOuterClass.Transaction submit(CommandServiceOuterClass.SubmitAndWaitForTransactionRequest r) {
                return CommandServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15,TimeUnit.SECONDS).submitAndWaitForTransaction(r).getTransaction();}
            public Iterator<UpdateServiceOuterClass.GetUpdatesResponse> updates(UpdateServiceOuterClass.GetUpdatesRequest r) {
                return UpdateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15,TimeUnit.SECONDS).getUpdates(r);}
            public Iterator<CommandCompletionServiceOuterClass.CompletionStreamResponse> completions(CommandCompletionServiceOuterClass.CompletionStreamRequest r) {
                return CommandCompletionServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15,TimeUnit.SECONDS).completionStream(r);}
        },channel);
    }
    SourceCatalogueLedger(String party,String pkg,String user,Path journal,Rpc rpc) {this(party,pkg,user,journal,rpc,null);}
    SourceCatalogueLedger(String party,String demoPackage,String implPackage,String user,Path journal,Rpc rpc) {
        this(party,demoPackage,user,journal,rpc);
        if(implPackage==null || !implPackage.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("explicit credential package required");
        credentialPackage=implPackage;
    }
    private SourceCatalogueLedger(String party,String pkg,String user,Path journal,Rpc rpc,ManagedChannel channel) {
        if(party==null || party.isBlank() || party.chars().anyMatch(Character::isWhitespace)
                || pkg==null || !pkg.matches("[0-9a-f]{64}") || user==null || user.isBlank())
            throw new IllegalArgumentException("explicit catalogue opener/package/user required");
        this.party=party;this.pkg=pkg;this.credentialPackage=pkg;this.user=user;this.journal=IntakeLedger.validateJournal(journal);
        this.rpc=Objects.requireNonNull(rpc);this.channel=channel;
    }
    private ValueOuterClass.Identifier id(String entity) {
        return IntakeLedger.id(entity.equals("SourceObservationCredential")?credentialPackage:pkg,
                entity.equals("SourceObservationCredential")?"Cap.Examples.BabyCdf.SourceObservationCredential":MODULE,entity);
    }
    private TransactionFilterOuterClass.EventFormat format(String... entities) {
        var filter=TransactionFilterOuterClass.Filters.newBuilder();
        for(String name:entities) filter.addCumulative(
                TransactionFilterOuterClass.CumulativeFilter.newBuilder().setTemplateFilter(
                        TransactionFilterOuterClass.TemplateFilter.newBuilder().setTemplateId(IntakeLedger.id(name.equals("SourceObservationCredential")?IntakeLedger.IMPL_PACKAGE_NAME:IntakeLedger.DEMO_PACKAGE_NAME, name.equals("SourceObservationCredential")?"Cap.Examples.BabyCdf.SourceObservationCredential":MODULE,name))));
        return TransactionFilterOuterClass.EventFormat.newBuilder().putFiltersByParty(party,filter.build()).setVerbose(true).build();
    }
    private TransactionFilterOuterClass.TransactionFormat transactions() {
        return TransactionFilterOuterClass.TransactionFormat.newBuilder().setEventFormat(format("SourceCheckpoint","SourceObservationCredential"))
                .setTransactionShape(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS).build();
    }
    private void identity(EventOuterClass.CreatedEvent event,String entity) throws IOException {
        if(!event.getTemplateId().equals(id(entity)) || !event.hasCreateArguments() || event.getContractId().isBlank()
                || !event.getWitnessPartiesList().contains(party) || !event.getSignatoriesList().equals(List.of(party)))
            throw new IOException("unexpected catalogue event identity");
        var r=event.getCreateArguments();var opener=IntakeLedger.field(r,"opener");
        if(!opener.hasParty() || !party.equals(opener.getParty()) || !REPOSITORY.equals(IntakeLedger.text(r,"repo")))
            throw new IOException("catalogue source key mismatch");
    }
    private List<EventOuterClass.CreatedEvent> active(long offset,String entityFilter) throws IOException {
        try {
            var stream=rpc.active(StateServiceOuterClass.GetActiveContractsRequest.newBuilder()
                    .setActiveAtOffset(offset).setEventFormat(format(entityFilter)).build());
            var result=new ArrayList<EventOuterClass.CreatedEvent>(); int count=0,bytes=0;
            while(stream.hasNext()) {
                var response=stream.next(); bytes+=response.getSerializedSize();
                if(++count>MAX_EVENTS || bytes>MAX_BYTES || response.hasIncompleteAssigned() || response.hasIncompleteUnassigned())
                    throw new IOException("bounded coherent catalogue ACS unavailable");
                if(response.hasActiveContract()) {
                    var event=response.getActiveContract().getCreatedEvent();
                    String entity=event.getTemplateId().getEntityName();
                    if(!entityFilter.equals(entity)) throw new IOException("unexpected catalogue template");
                    identity(event,entity);result.add(event);
                }
            }
            return result;
        } catch(io.grpc.StatusRuntimeException e) {throw new IOException("catalogue ACS unavailable",e);}
    }
    private State state(EventOuterClass.CreatedEvent event) throws IOException {
        identity(event,"SourceCheckpoint");
        var r=event.getCreateArguments();
        fields(r,Set.of("opener","repo","schema","highWater","generation","phase","pageToken","inProgress",
                "completedFullGeneration","overlapsSinceFull","scanFingerprint"));
        if(!IntakeLedger.text(r,"schema").equals(SourceObservationCanonical.SCHEME)) throw new IOException("legacy source checkpoint requires explicit migration");
        long high=IntakeLedger.number(r,"highWater"),gen=IntakeLedger.number(r,"generation"),full=IntakeLedger.number(r,"completedFullGeneration"),
                overlaps=IntakeLedger.number(r,"overlapsSinceFull");
        String phase=constructor(IntakeLedger.field(r,"phase")),token=IntakeLedger.text(r,"pageToken"),fingerprint=IntakeLedger.text(r,"scanFingerprint");
        var progress=IntakeLedger.field(r,"inProgress");
        if(high<0 || gen<0 || full<0 || full>gen || overlaps<0 || overlaps>3 || token.length()>512 || fingerprint.length()>64
                || !Set.of("FullSweep","OverlapSweep").contains(phase) || !progress.hasBool())
            throw new IOException("invalid catalogue checkpoint");
        return new State(event.getContractId(),r,high,gen,phase,token,progress.getBool(),full,overlaps,fingerprint);
    }
    private Optional<State> checkpoint(List<EventOuterClass.CreatedEvent> rows) throws IOException {
        State found=null;
        for(var e:rows) if(e.getTemplateId().equals(id("SourceCheckpoint"))) {
            if(found!=null) throw new IOException("duplicate catalogue checkpoint key");found=state(e);
        }
        return Optional.ofNullable(found);
    }
    private CommandsOuterClass.Commands commands(String command,CommandsOuterClass.Command action) {
        return CommandsOuterClass.Commands.newBuilder().setUserId(user).setCommandId(command).addActAs(party)
                .setDeduplicationDuration(com.google.protobuf.Duration.newBuilder().setSeconds(DEDUPLICATION_SECONDS)).addCommands(action).build();
    }
    private CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request(CommandsOuterClass.Commands commands) {
        return CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.newBuilder().setCommands(commands)
                .setTransactionFormat(transactions()).build();
    }
    @FunctionalInterface interface IntentWriter {void write(Path journal,String name,byte[] payload) throws IOException;}
    IntentWriter intentWriter=IntakeLedger::recordSourceMarker;
    private void intent(String command,CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request,long offset) throws IOException {
        // Offset and exact typed command survive process restart. Exclusive creation is the send gate.
        if(request.getSerializedSize()>999_992) throw new IOException("source intent exceeds durable payload limit; split batch before submission");
        var payload=java.nio.ByteBuffer.allocate(8+request.getSerializedSize()).putLong(offset).put(request.toByteArray()).array();
        intentWriter.write(journal,command+".intent",payload);
    }
    private long end() throws IOException {
        try {return rpc.end();} catch(io.grpc.StatusRuntimeException e) {throw new IOException("catalogue ledger end unavailable",e);}
    }
    private Path marker(String command,String suffix) throws IOException {
        if(!command.matches("babycdf-source-v2-[0-9a-f]{64}")) throw new IOException("invalid catalogue command identity");
        return journal.resolve(command+suffix);
    }
    private void reconcilePending() throws IOException {
        try(var legacy=Files.newDirectoryStream(journal,"babycdf-source-*.intent")) {
            for(Path path:legacy) if(!path.getFileName().toString().startsWith("babycdf-source-v2-"))
                throw new IOException("legacy source intent requires explicit reconciliation; no replay");
        }
        try(var paths=Files.newDirectoryStream(journal,"babycdf-source-v2-*.intent")) {
            int count=0;
            for(Path path:paths) {
                if(++count>10000) throw new IOException("source journal reconciliation bound exceeded");
                byte[] bytes=IntakeLedger.readMarker(path);
                if(bytes.length<9) throw new IOException("invalid source intent");
                var request=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(Arrays.copyOfRange(bytes,8,bytes.length));
                var commands=request.getCommands();
                if(commands.getCommandsCount()!=1) throw new IOException("invalid source intent command count");
                if(!path.getFileName().toString().equals(commands.getCommandId()+".intent")) throw new IOException("source intent filename mismatch");
                if(commands.getCommands(0).hasCreate()) {
                    var create=commands.getCommands(0).getCreate();
                    if(!create.getTemplateId().equals(id("SourceCheckpoint"))
                            || !IntakeLedger.text(create.getCreateArguments(),"schema").equals(SourceObservationCanonical.SCHEME))
                        throw new IOException("legacy source creation schema; no replay");
                    continue;
                }
                var pending=commands.getCommands(0).getExercise();
                if(!pending.getTemplateId().equals(id("SourceCheckpoint")) || !pending.getChoice().equals("CommitBatch"))
                    throw new IOException("unsupported source intent command schema");
                canonicalArgument(pending.getChoiceArgument()); // Validate v2 even when a terminal receipt exists.
                Path receipt=marker(commands.getCommandId(),".receipt");
                if(Files.exists(receipt,LinkOption.NOFOLLOW_LINKS)) {
                    String terminal=new String(IntakeLedger.readMarker(receipt),StandardCharsets.US_ASCII);
                    String binding=SourceObservation.hash(Base64.getEncoder().encodeToString(bytes));
                    var status=receipt(terminal,binding,beginOffset(bytes));
                    if(status.rejected && !status.settled) throw new IOException("source command definitely rejected; operator reconciliation required; no automatic retry");
                    continue; // Local completion status only. proof() still requires ledger evidence.
                }
                var batch=pendingBatch(bytes,commands);
                if(proof(batch).isEmpty() && !settle(batch,bytes,commands))
                    throw new JavaSourceIngestion.CatalogueUncertainException("pending source command requires transaction proof; no new scan or replay");
            }
        }
    }
    private JavaSourceIngestion.Batch pendingBatch(byte[] bytes,CommandsOuterClass.Commands commands) throws IOException {
        var exercise=commands.getCommands(0).getExercise();
        long begin=java.nio.ByteBuffer.wrap(bytes).getLong();
        var pre=checkpoint(active(begin,"SourceCheckpoint"))
                .orElseThrow(()->new IOException("historical source checkpoint unavailable; reconciliation blocked"));
        if(!pre.cid.equals(exercise.getContractId())) throw new IOException("historical source checkpoint CID mismatch");
        var args=fields(exercise.getChoiceArgument().getRecord(),Set.of("items","scanPhase","nextToken","complete"));
        var observations=new ArrayList<SourceObservation>();
        for(var value:args.get("items").getList().getElementsList()) observations.add(observation(value.getRecord()));
        return new JavaSourceIngestion.Batch(pre.checkpoint(),new JavaSourceIngestion.Page(observations,
                text(args.get("nextToken")),args.get("complete").getBool()),commands.getCommandId());
    }
    @Override public synchronized boolean settledRejection(JavaSourceIngestion.Batch batch) throws IOException {
        String command=batch.commandId();
        Path path=marker(command,".intent");
        if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS)) return false;
        byte[] bytes=IntakeLedger.readMarker(path);
        long begin=beginOffset(bytes);
        var commands=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(Arrays.copyOfRange(bytes,8,bytes.length)).getCommands();
        if(!commands.getCommandId().equals(command) || commands.getCommandsCount()!=1 || !commands.getCommands(0).hasExercise()) return false;
        Path receipt=marker(command,".receipt");
        if(Files.exists(receipt,LinkOption.NOFOLLOW_LINKS))
            return receipt(new String(IntakeLedger.readMarker(receipt),StandardCharsets.US_ASCII),
                    SourceObservation.hash(Base64.getEncoder().encodeToString(bytes)),begin).settled;
        return settle(pendingBatch(bytes,commands),bytes,commands);
    }
    private boolean settle(JavaSourceIngestion.Batch batch,byte[] bytes,CommandsOuterClass.Commands commands) throws IOException {
        long begin=beginOffset(bytes),end=end();
        if(end<=begin) return false;
        var search=search(batch,end);
        if(!search.absent()) return false;
        String consumed=commands.getCommands(0).getExercise().getContractId();
        var current=checkpoint(active(end,"SourceCheckpoint"));
        if(current.isEmpty() || !current.get().cid.equals(consumed)) return false;
        var rejection=rejection(commands,begin,end);
        if(rejection.isEmpty()) return false;
        var r=rejection.get();
        terminal(commands.getCommandId(),bytes,"REJECTED",r.code()+"|settled;begin="+begin+";end="+end+";completion="+r.offset()
                +";checkpoint="+r.checkpoint()+";error="+r.error()+";record="+r.record()+";observed="+r.observed()+";active="+consumed);
        return true;
    }
    private record Rejection(String code,String error,long offset,long checkpoint,java.time.Instant record,java.time.Instant observed) { }
    private static java.time.Instant instant(com.google.protobuf.Timestamp time) {
        return java.time.Instant.ofEpochSecond(time.getSeconds(),time.getNanos());
    }
    private Optional<Rejection> rejection(CommandsOuterClass.Commands commands,long begin,long end) throws IOException {
        var window=java.time.Duration.ofSeconds(commands.getDeduplicationDuration().getSeconds(),commands.getDeduplicationDuration().getNanos());
        if(window.compareTo(java.time.Duration.ofSeconds(DEDUPLICATION_SECONDS))<0) return Optional.empty();
        var scope=io.grpc.Context.current().withCancellation();
        var previous=scope.attach();
        try {
            var stream=rpc.completions(CommandCompletionServiceOuterClass.CompletionStreamRequest.newBuilder()
                    .setUserId(user).addParties(party).setBeginExclusive(begin).build());
            CompletionOuterClass.Completion match=null;int count=0;
            while(stream.hasNext()) {
                var response=stream.next();
                if(++count>MAX_EVENTS) return Optional.empty();
                if(response.hasCompletion()) {
                    var completion=response.getCompletion();
                    if(!completion.getCommandId().equals(commands.getCommandId())) continue;
                    if(match!=null) return Optional.empty();
                    match=completion;
                } else if(response.hasOffsetCheckpoint() && response.getOffsetCheckpoint().getOffset()>=end) {
                    if(match==null || !match.hasStatus() || match.getStatus().getCode()==0 || !match.getUpdateId().isEmpty()
                            || !match.getUserId().equals(user) || !match.getActAsList().equals(List.of(party))
                            || match.getOffset()<=begin || match.getOffset()>end || !match.hasSynchronizerTime()) return Optional.empty();
                    var code=io.grpc.Status.fromCodeValue(match.getStatus().getCode()).getCode();
                    var error=java.util.regex.Pattern.compile("^([A-Z0-9_]{1,64})\\(").matcher(match.getStatus().getMessage());
                    if(code!=io.grpc.Status.Code.ABORTED || !error.find() || !SETTLED_ERRORS.contains(error.group(1))) return Optional.empty();
                    var time=match.getSynchronizerTime();
                    var observed=response.getOffsetCheckpoint().getSynchronizerTimesList().stream()
                            .filter(t->t.getSynchronizerId().equals(time.getSynchronizerId()) && t.hasRecordTime()).findFirst();
                    if(!time.hasRecordTime() || observed.isEmpty()) return Optional.empty();
                    var record=instant(time.getRecordTime());var now=instant(observed.get().getRecordTime());
                    if(!now.isAfter(record.plus(window))) return Optional.empty();
                    return Optional.of(new Rejection(code.name(),error.group(1),match.getOffset(),
                            response.getOffsetCheckpoint().getOffset(),record,now));
                }
            }
            return Optional.empty();
        } catch(io.grpc.StatusRuntimeException e) {return Optional.empty();}
        finally {scope.detach(previous);scope.cancel(null);}
    }
    /**
     * The catalogue's own PR-number high-water mark, but ONLY when it can be trusted as COMPLETE.
     *
     * <p>Empty unless a full generation has completed ({@code completedFullGeneration >= 1}) and no
     * sweep is currently in progress ({@code !inProgress}). Both halves are required, and this is
     * why: {@code CommitBatch} commits page by page in ascending {@code updated} order, so a sweep
     * that is still running, or one that was interrupted, leaves a PARTIAL catalogue whose maximum
     * number is arbitrary rather than the real maximum. {@code highWater} itself is nondecreasing
     * and derived only from confirmed batch item numbers, so it never regresses; what it cannot do
     * on its own is tell a caller whether it has yet SEEN the whole repository.
     *
     * <p>Exists for {@code INTAKE_INCREMENTAL_ADMIT=new}, whose admission boundary is exactly this
     * number and must never be taken from an incomplete catalogue: a boundary that is too low is
     * immovable, so every uncatalogued proposal above it would be treated as new. Empty therefore
     * means "do not establish a boundary yet", never "the boundary is zero".
     *
     * <p>Spans BOTH proposals and milestones, because {@code highWater} is maintained over every
     * confirmed observation and GitHub issues and pull requests share one number sequence.
     */
    public synchronized boolean completedGeneration() throws IOException {
        return checkpoint(active(end(),"SourceCheckpoint")).filter(state->state.full()>=1).isPresent();
    }
    public synchronized java.util.OptionalLong completedHighWater() throws IOException {
        var found=checkpoint(active(end(),"SourceCheckpoint"));
        if(found.isEmpty()) return java.util.OptionalLong.empty();
        var state=found.get();
        if(state.progress() || state.full()<1) return java.util.OptionalLong.empty();
        return java.util.OptionalLong.of(state.high());
    }
    public synchronized JavaSourceIngestion.Checkpoint checkpoint() throws IOException {
        reconcilePending();
        try {
            var found=checkpoint(active(end(),"SourceCheckpoint")); if(found.isPresent()) return found.get().checkpoint();
            String command="babycdf-source-v2-"+SourceObservation.hash("create|"+pkg+"|"+party+"|"+REPOSITORY);
            var initial=record("opener",ValueOuterClass.Value.newBuilder().setParty(party).build(),"repo",text(REPOSITORY),"schema",text(SourceObservationCanonical.SCHEME),
                    "highWater",integer(0),"generation",integer(0),"phase",constructor("FullSweep"),"pageToken",text(""),
                    "inProgress",bool(false),"completedFullGeneration",integer(0),"overlapsSinceFull",integer(0),"scanFingerprint",text(""));
            var create=CommandsOuterClass.Command.newBuilder().setCreate(CommandsOuterClass.CreateCommand.newBuilder()
                    .setTemplateId(id("SourceCheckpoint")).setCreateArguments(initial.getRecord())).build();
            var request=request(commands(command,create));
            try {
                Path existing=marker(command,".intent");
                if(Files.exists(existing,LinkOption.NOFOLLOW_LINKS)) {
                    byte[] bytes=IntakeLedger.readMarker(existing);beginOffset(bytes);
                    var original=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(Arrays.copyOfRange(bytes,8,bytes.length));
                    if(!original.equals(request)) throw new IOException("checkpoint creation intent changed; no RPC");
                    // Only keyed CREATE may resume identical bytes: uniqueness is the ledger concurrency guard.
                    submitScoped(original);
                } else {intent(command,request,end());submitScoped(request);}
            }
            catch(IOException | io.grpc.StatusRuntimeException failure) {
                // A keyed creation race is reconciled only by authoritative source-key/CID readback.
                found=checkpoint(active(end(),"SourceCheckpoint"));
                if(found.isEmpty()) throw new IOException("checkpoint creation uncertain; no replay",failure);
                return found.get().checkpoint();
            }
            return checkpoint(active(end(),"SourceCheckpoint")).orElseThrow(()->new IOException("checkpoint create lacks source-key proof")).checkpoint();
        } catch(io.grpc.StatusRuntimeException e) {throw new IOException("catalogue checkpoint unavailable",e);}
    }
    private Map<Long,JavaSourceIngestion.Stored> stored(List<EventOuterClass.CreatedEvent> rows) throws IOException {
        var result=new HashMap<Long,JavaSourceIngestion.Stored>();
        for(var event:rows) if(event.getTemplateId().equals(id("SourceObservationCredential"))) {
            identity(event,"SourceObservationCredential");var r=event.getCreateArguments();
            var decoded=CanonicalSourceCredential.decode(event,party);
            var observation=decoded.observation();long version=decoded.version();
            if(result.put(observation.number(),new JavaSourceIngestion.Stored(observation,version,IntakeLedger.text(r,"fingerprint")))!=null)
                throw new IOException("duplicate source number key");
        }
        return result;
    }
    public synchronized void recordClosedWithoutVote(long number, String evidenceDigest) throws IOException {
        if (completedHighWater().isEmpty()) throw new IOException("catalogue disposition requires complete catalogue");
        var item=items(Set.of(number)).get(number);
        if (item==null || !item.observation().state().equals("closed") || !evidenceDigest.matches("[0-9a-f]{64}"))
            throw new IOException("invalid closed catalogue disposition");
        var state=checkpoint(active(end(),"SourceCheckpoint")).orElseThrow();
        var argument=record("number",integer(number),"sourceFingerprint",text(item.fingerprint()),
                "evidenceDigest",text(evidenceDigest));
        var action=CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder()
                .setTemplateId(id("SourceCheckpoint")).setContractId(state.cid())
                .setChoice("RecordClosedWithoutVote").setChoiceArgument(argument)).build();
        if (closedDispositionExists(number,item.fingerprint(),evidenceDigest)) return;
        try { submitScoped(request(commands("babycdf-catalogue-closed-"+number+"-"+evidenceDigest,action))); }
        catch (IOException uncertain) {
            if (!closedDispositionExists(number,item.fingerprint(),evidenceDigest))
                throw new IOException("catalogue disposition uncertain; reconcile before retry",uncertain);
        }
        if (!closedDispositionExists(number,item.fingerprint(),evidenceDigest))
            throw new IOException("catalogue disposition lacks authoritative proof");
    }

    synchronized boolean closedCohortDisposition(CatalogueGenerationView.Source source) throws IOException {
        String evidence = null;
        for (var event : active(end(), "CatalogueDisposition")) {
            var record = event.getCreateArguments();
            if (IntakeLedger.number(record, "number") != source.number()
                    || !IntakeLedger.text(record, "sourceFingerprint").equals(source.fingerprint())) continue;
            String digest = IntakeLedger.text(record, "evidenceDigest");
            if (evidence != null || !digest.matches("[0-9a-f]{64}")
                    || !IntakeLedger.text(record, "disposition").equals("closed without vote"))
                throw new IOException("catalogue disposition evidence conflict");
            evidence = digest;
        }
        return evidence != null;
    }
    private boolean closedDispositionExists(long number,String fingerprint,String evidence) throws IOException {
        boolean found=false;
        for(var event:active(end(),"CatalogueDisposition")) {
            var record=event.getCreateArguments();
            if(IntakeLedger.number(record,"number")!=number
                    || !IntakeLedger.text(record,"sourceFingerprint").equals(fingerprint)) continue;
            if(found || !IntakeLedger.text(record,"evidenceDigest").equals(evidence)
                    || !IntakeLedger.text(record,"disposition").equals("closed without vote"))
                throw new IOException("catalogue disposition evidence conflict");
            found=true;
        }
        return found;
    }

    private CatalogueGenerationView.Checkpoint captureCheckpoint;
    private List<CatalogueGenerationView.Source> captureInventory = List.of();
    private int capturePosition;
    private Path captureCursor() { return journal.resolve("catalogue-capture.cursor"); }
    private void saveCapture() throws IOException {
        String body = captureCheckpoint.cid() + "\n" + capturePosition + "\n";
        Path next = Files.createTempFile(journal, "capture-cursor-", ".pending");
        try (var output = java.nio.channels.FileChannel.open(next, StandardOpenOption.WRITE)) {
            var bytes = StandardCharsets.UTF_8.encode(body + SourceObservation.hash(body) + "\n");
            while (bytes.hasRemaining()) output.write(bytes);
            output.force(true);
        }
        Files.move(next, captureCursor(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        try (var directory = java.nio.channels.FileChannel.open(journal, StandardOpenOption.READ)) { directory.force(true); }
    }
    private int restoredCapturePosition(String cid) throws IOException {
        Path path = captureCursor();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return 0;
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 65536)
            throw new IOException("invalid capture cursor");
        String[] parts = Files.readString(path).split("\n");
        if (parts.length != 3 || !SourceObservation.hash(parts[0] + "\n" + parts[1] + "\n").equals(parts[2]))
            throw new IOException("capture cursor integrity mismatch");
        try {
            int position = Integer.parseInt(parts[1]);
            if (position < 0 || position > 10000) throw new NumberFormatException();
            return parts[0].equals(cid) ? position : 0;
        } catch (NumberFormatException invalid) { throw new IOException("invalid capture position", invalid); }
    }
    public synchronized Optional<CatalogueGenerationView.Cohort> captureCohort(int pageBudget) throws IOException {
        if (pageBudget < 1 || pageBudget > 200) throw new IllegalArgumentException("cohort page budget must be 1..200");
        var fresh = checkpoint(active(end(), "SourceCheckpoint"));
        if (fresh.isEmpty() || fresh.get().progress() || fresh.get().full() < 1) {
            captureCheckpoint = null;
            captureInventory = List.of();
            capturePosition = 0;
            return Optional.empty();
        }
        var state = fresh.get();
        var current = new CatalogueGenerationView.Checkpoint(state.cid(), state.generation(),
                state.fingerprint(), state.progress(), true);
        if (captureCheckpoint != null && !captureCheckpoint.equals(current)) {
            captureCheckpoint = null;
            captureInventory = List.of();
            capturePosition = 0;
        }
        if (captureCheckpoint != null) {
            capturePosition = Math.min(captureInventory.size(), capturePosition + pageBudget * 50);
            if (capturePosition < captureInventory.size()) { saveCapture(); return Optional.empty(); }
            var verified = checkpoint(active(end(), "SourceCheckpoint"));
            if (verified.isEmpty() || !verified.get().cid().equals(captureCheckpoint.cid()) || verified.get().progress()) {
                captureCheckpoint = null;
                captureInventory = List.of();
                capturePosition = 0;
                return Optional.empty();
            }
            var complete = new CatalogueGenerationView.Cohort(captureCheckpoint, captureInventory);
            captureCheckpoint = null;
            captureInventory = List.of();
            capturePosition = 0;
            return Optional.of(complete);
        }
        final var inventory = new ArrayList<CatalogueGenerationView.Source>();
        var reader = new CatalogueGenerationView.Reader() {
            public CatalogueGenerationView.Checkpoint checkpoint() throws IOException {
                var found = SourceCatalogueLedger.this.checkpoint(active(end(), "SourceCheckpoint"));
                if (found.isEmpty()) throw new IOException("catalogue checkpoint missing");
                var state = found.get();
                return new CatalogueGenerationView.Checkpoint(state.cid(), state.generation(),
                        state.fingerprint(), state.progress(), state.full() >= 1);
            }
            public CatalogueGenerationView.Page page(String token, int limit) throws IOException {
                if (token.isEmpty()) {
                    var rows = active(end(), "SourceObservationCredential");
                    stored(rows); // Validate duplicate keys and canonical credential shape before capture.
                    for (var event : rows) {
                        var decoded = CanonicalSourceCredential.decode(event, party);
                        inventory.add(new CatalogueGenerationView.Source(decoded.observation().number(),
                                event.getContractId(), IntakeLedger.text(event.getCreateArguments(), "fingerprint")));
                    }
                    inventory.sort(Comparator.comparingLong(CatalogueGenerationView.Source::number));
                }
                int start;
                try { start = token.isEmpty() ? 0 : Integer.parseInt(token); }
                catch (NumberFormatException invalid) { throw new IOException("invalid cohort cursor", invalid); }
                if (start < 0 || start > inventory.size()) throw new IOException("invalid cohort cursor");
                int finish = Math.min(start + limit, inventory.size());
                return new CatalogueGenerationView.Page(inventory.subList(start, finish),
                        finish == inventory.size() ? "" : Integer.toString(finish));
            }
        };
        var captured = CatalogueGenerationView.capture(reader, pageBudget);
        if (captured.isEmpty() && !inventory.isEmpty()) {
            var after = reader.checkpoint();
            if (current.equals(after) && !after.inProgress()) {
                captureCheckpoint = current;
                captureInventory = List.copyOf(inventory);
                capturePosition = Math.min(inventory.size(), restoredCapturePosition(current.cid()) + pageBudget * 50);
                saveCapture();
                if (capturePosition == inventory.size()) {
                    var result = new CatalogueGenerationView.Cohort(current, captureInventory);
                    captureCheckpoint = null;
                    captureInventory = List.of();
                    capturePosition = 0;
                    return Optional.of(result);
                }
            }
        }
        return captured;
    }

    public synchronized List<CatalogueGenerationView.Source> openingSources(String kind) throws IOException {
        if (!Set.of("proposals", "milestones").contains(kind)) throw new IllegalArgumentException("explicit source kind required");
        var rows = active(end(), "SourceObservationCredential");
        stored(rows);
        if (rows.size() > 10000) throw new IOException("opening inventory bound exceeded; no selection performed");
        var expected = kind.equals("proposals") ? SourceObservation.Kind.PROPOSAL : SourceObservation.Kind.MILESTONE;
        var selected = new ArrayList<CatalogueGenerationView.Source>();
        for (var event : rows) {
            var decoded = CanonicalSourceCredential.decode(event, party);
            if (decoded.observation().kind() == expected)
                selected.add(new CatalogueGenerationView.Source(decoded.observation().number(), event.getContractId(),
                        IntakeLedger.text(event.getCreateArguments(), "fingerprint")));
        }
        return selected.stream().sorted(Comparator.comparingLong(CatalogueGenerationView.Source::number)).toList();
    }

    public synchronized boolean currentCohortSource(CatalogueGenerationView.Source source) throws IOException {
        var rows = active(end(), "SourceObservationCredential");
        stored(rows);
        for (var event : rows) {
            if (!event.getContractId().equals(source.contractId())) continue;
            var decoded = CanonicalSourceCredential.decode(event, party);
            return decoded.observation().number() == source.number()
                    && IntakeLedger.text(event.getCreateArguments(), "fingerprint").equals(source.fingerprint());
        }
        return false;
    }

    public synchronized List<Long> replayCandidates() throws IOException {
        if (completedHighWater().isEmpty())
            throw new IOException("BLOCKED: historical discovery requires a completed full catalogue with no active sweep");
        var all = stored(active(end(),"SourceObservationCredential"));
        if (all.size() > 10000) throw new IOException("historical catalogue inventory bound exceeded");
        return all.values().stream().map(JavaSourceIngestion.Stored::observation)
                .filter(observation -> observation.kind() == SourceObservation.Kind.PROPOSAL)
                .sorted(Comparator.comparing(SourceObservation::updatedAt).thenComparingLong(SourceObservation::number))
                .map(SourceObservation::number).toList();
    }

    public Map<Long,JavaSourceIngestion.Stored> items(Set<Long> numbers) throws IOException {
        if(numbers.size()>50) throw new IOException("source lookup exceeds batch bound");
        var all=stored(active(end(),"SourceObservationCredential"));all.keySet().retainAll(numbers);return Map.copyOf(all);
    }
    private CommandServiceOuterClass.SubmitAndWaitForTransactionRequest batchRequest(JavaSourceIngestion.Batch batch,State before) throws IOException {
        String phase=before.progress?before.phase:"FullSweep"; // Full sweeps are always valid; no hidden overlap cursor policy.
        if(!batch.before().equals(before.checkpoint()) || (!batch.page().complete() && batch.page().nextToken().equals(before.token)))
            throw new IOException("stale source checkpoint; reread authoritative state");
        var values=ValueOuterClass.List.newBuilder();
        for(var o:batch.page().items()) values.addElements(observation(o));
        var args=record("items",ValueOuterClass.Value.newBuilder().setList(values).build(),"scanPhase",constructor(phase),
                "nextToken",text(batch.page().nextToken()),"complete",bool(batch.page().complete()));
        var exercise=CommandsOuterClass.Command.newBuilder().setExercise(CommandsOuterClass.ExerciseCommand.newBuilder()
                .setTemplateId(id("SourceCheckpoint")).setContractId(before.cid).setChoice("CommitBatch").setChoiceArgument(args)).build();
        return request(commands(batch.commandId(),exercise));
    }
    public synchronized void commit(JavaSourceIngestion.Batch batch) throws IOException {
        marker(batch.commandId(),".intent");
        long offset;
        CommandServiceOuterClass.SubmitAndWaitForTransactionRequest request;
        try {
            offset=end();var before=checkpoint(active(offset,"SourceCheckpoint")).orElseThrow(()->new IOException("source checkpoint absent"));
            request=batchRequest(batch,before);
            if(request.getSerializedSize()>999_992) throw new IOException("source intent exceeds limit; split batch");
        } catch(IOException failure) {throw new JavaSourceIngestion.PreTransmission("source preflight failed before durable intent or RPC",failure);}
        try {intent(batch.commandId(),request,offset);}
        catch(IOException | SecurityException failure) {
            if(Files.notExists(marker(batch.commandId(),".intent"),LinkOption.NOFOLLOW_LINKS))
                throw new JavaSourceIngestion.PreTransmission("source intent persistence failed without marker; no RPC",failure);
            throw new JavaSourceIngestion.CatalogueUncertainException("source intent exists or persistence state uncertain; no RPC or replay",failure);
        } // Existing/partial marker never authorizes a second batch submit.
        try {
            submitScoped(request); // Response alone is never terminal proof.
        } catch(io.grpc.StatusRuntimeException e) {
            String code=e.getStatus().getCode().name();
            if(IntakeLedger.definite(code)) {
                byte[] bytes=IntakeLedger.readMarker(marker(batch.commandId(),".intent"));
                terminal(batch.commandId(),bytes,"REJECTED",code+"|-");
                throw new IOException("source command definitely rejected; cursor unchanged; explicit operator reconciliation required",e);
            }
            throw new JavaSourceIngestion.CatalogueUncertainException("source submission unconfirmed; reconcile only",e);
        } catch(IOException failure) {
            for(Throwable cause=failure;cause!=null;cause=cause.getCause())
                if(cause instanceof io.grpc.StatusRuntimeException status
                        && IntakeLedger.definite(status.getStatus().getCode().name())) throw failure;
            throw new JavaSourceIngestion.CatalogueUncertainException("source submission unconfirmed; reconcile only",failure);
        }
    }
    record Receipt(boolean rejected,boolean settled,long offset,String updateId) { }
    private static long beginOffset(byte[] bytes) throws IOException {
        if(bytes.length<9) throw new IOException("invalid source intent");
        long begin=java.nio.ByteBuffer.wrap(bytes).getLong();
        if(begin<0) throw new IOException("invalid source intent offset");return begin;
    }
    private static Receipt receipt(String value,String binding,long begin) throws IOException {
        var parts=value.split("[|]",-1);
        if(parts.length!=4 || !parts[1].equals(binding)) throw new IOException("invalid source terminal receipt binding");
        if(parts[0].equals("REJECTED")) {
            if(parts[3].startsWith("settled;") && parts[2].matches("[A-Z_]{1,32}") && parts[3].matches("settled;[A-Za-z0-9_;=:.,-]{1,900}"))
                return new Receipt(true,true,0,"");
            if(!IntakeLedger.definite(parts[2]) || !parts[3].equals("-")) throw new IOException("invalid source rejection receipt");
            return new Receipt(true,false,0,"");
        }
        if(!parts[0].equals("CONFIRMED") || !parts[2].matches("[0-9]{1,19}")
                || !parts[3].matches("[A-Za-z0-9_:-]{1,255}")) throw new IOException("invalid source confirmation receipt");
        try {long offset=Long.parseLong(parts[2]);if(offset<=begin) throw new IOException("invalid source confirmation offset");
            return new Receipt(false,false,offset,parts[3]);}
        catch(NumberFormatException e) {throw new IOException("invalid source confirmation offset");}
    }
    private void terminal(String command,byte[] intent,String outcome,String detail) throws IOException {
        String binding=SourceObservation.hash(Base64.getEncoder().encodeToString(intent));
        byte[] payload=(outcome+"|"+binding+"|"+detail).getBytes(StandardCharsets.US_ASCII);
        Path path=marker(command,".receipt");
        if(Files.exists(path,LinkOption.NOFOLLOW_LINKS)) {
            if(!Arrays.equals(payload,IntakeLedger.readMarker(path))) throw new IOException("conflicting source terminal receipt");
        } else IntakeLedger.recordSourceMarker(journal,command+".receipt",payload);
    }
    public synchronized Optional<JavaSourceIngestion.Proof> proof(JavaSourceIngestion.Batch expected) throws IOException {
        return search(expected,-1).found();
    }
    record Search(Optional<JavaSourceIngestion.Proof> found,boolean absent) { }
    private Search search(JavaSourceIngestion.Batch expected,long horizon) throws IOException {
        var none=new Search(Optional.empty(),false);
        Path path=marker(expected.commandId(),".intent");
        if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS)) return none;
        byte[] bytes=IntakeLedger.readMarker(path);
        if(bytes.length<9) throw new IOException("invalid source intent");
        var buffer=java.nio.ByteBuffer.wrap(bytes);long begin=buffer.getLong();
        // Local intent binds the lookup range and the pre-checkpoint, never establishes execution.
        var request=CommandServiceOuterClass.SubmitAndWaitForTransactionRequest.parseFrom(Arrays.copyOfRange(bytes,8,bytes.length));
        if(!request.getCommands().getCommandId().equals(expected.commandId())) return none;
        long end=horizon<0?end():horizon;
        String terminalUpdateId=null;
        Path receipt=marker(expected.commandId(),".receipt");
        if(Files.exists(receipt,LinkOption.NOFOLLOW_LINKS)) {
            String outcome=new String(IntakeLedger.readMarker(receipt),StandardCharsets.US_ASCII);
            String binding=SourceObservation.hash(Base64.getEncoder().encodeToString(bytes));
            var terminal=receipt(outcome,binding,begin);
            if(terminal.rejected) return none;
            end=terminal.offset;terminalUpdateId=terminal.updateId;
        }
        if(horizon<0 && terminalUpdateId==null && end<=begin) {
            long started=proofClock.getAsLong(),remaining=proofWaitMillis;
            while(end<=begin && remaining>0) {
                long interval=Math.min(250,remaining);
                try {proofPause.sleep(interval);}
                catch(InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("source proof wait interrupted",interrupted);
                }
                remaining=Math.min(remaining-interval,proofWaitMillis-
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(proofClock.getAsLong()-started));
                end=end();
            }
        }
        if(end<=begin) return none;
        try {
            var updates=rpc.updates(UpdateServiceOuterClass.GetUpdatesRequest.newBuilder().setBeginExclusive(begin).setEndInclusive(end)
                    .setUpdateFormat(TransactionFilterOuterClass.UpdateFormat.newBuilder().setIncludeTransactions(transactions())).build());
            int count=0,size=0;Optional<JavaSourceIngestion.Proof> found=Optional.empty();boolean seen=false;
            while(updates.hasNext()) {
                var response=updates.next();size+=response.getSerializedSize();
                if(++count>MAX_EVENTS || size>MAX_BYTES) throw new IOException("source reconciliation window exceeds bound");
                if(response.hasTransaction() && response.getTransaction().getCommandId().equals(expected.commandId())) {
                    seen=true;
                    if(found.isPresent()) throw new IOException("ambiguous source command transactions");
                    if(terminalUpdateId!=null && (!terminalUpdateId.equals(response.getTransaction().getUpdateId())
                            || response.getTransaction().getOffset()!=end)) return none;
                    found=attest(response.getTransaction(),request,expected,begin);
                    if(found.isPresent()) terminal(expected.commandId(),bytes,"CONFIRMED",response.getTransaction().getOffset()+"|"+response.getTransaction().getUpdateId());
                }
            }
            return new Search(found,!seen);
        } catch(io.grpc.StatusRuntimeException e) {throw new IOException("source transaction evidence unavailable",e);}
    }
    // Verbose readback enriches type IDs absent from submitted values. Compare
    // the closed, decoded argument schema, retaining all observation evidence.
    private ValueOuterClass.Value canonicalArgument(ValueOuterClass.Value value) throws IOException {
        if(!value.hasRecord()) throw new IOException("invalid source choice argument");
        var args=fields(value.getRecord(),Set.of("items","scanPhase","nextToken","complete"));
        if(!args.get("items").hasList() || !args.get("complete").hasBool()) throw new IOException("invalid source choice argument");
        var items=ValueOuterClass.List.newBuilder();
        for(var item:args.get("items").getList().getElementsList()) {
            if(!item.hasRecord()) throw new IOException("invalid source choice observation");
            items.addElements(observation(observation(item.getRecord())));
        }
        return record("items",ValueOuterClass.Value.newBuilder().setList(items).build(),
                "scanPhase",constructor(constructor(args.get("scanPhase"))),
                "nextToken",text(text(args.get("nextToken"))),"complete",bool(args.get("complete").getBool()));
    }
    private boolean sameArgument(ValueOuterClass.Value submitted,ValueOuterClass.Value committed) {
        try {return canonicalArgument(submitted).equals(canonicalArgument(committed));}
        catch(IOException invalid) {return false;}
    }
    private Optional<JavaSourceIngestion.Proof> attest(TransactionOuterClass.Transaction tx,
            CommandServiceOuterClass.SubmitAndWaitForTransactionRequest intent,JavaSourceIngestion.Batch expected,long proofBegin) throws IOException {
        if(tx.getUpdateId().isBlank() || !tx.getCommandId().equals(expected.commandId()) || tx.getEventsCount()>256
                || tx.getSerializedSize()>MAX_BYTES) return Optional.empty();
        var creates=new ArrayList<EventOuterClass.CreatedEvent>();EventOuterClass.ExercisedEvent commit=null;
        for(var event:tx.getEventsList()) {
            if(event.hasCreated()) creates.add(event.getCreated());
            if(event.hasExercised() && event.getExercised().getTemplateId().equals(id("SourceCheckpoint"))
                    && event.getExercised().getChoice().equals("CommitBatch")) {
                if(commit!=null) return Optional.empty();commit=event.getExercised();
            }
        }
        if(commit==null || !commit.getConsuming() || !commit.getActingPartiesList().equals(List.of(party))
                || !commit.getContractId().equals(expected.before().cid()) || !commit.hasChoiceArgument()) return Optional.empty();
        var submitted=intent.getCommands();
        if(submitted.getCommandsCount()!=1 || !submitted.getActAsList().equals(List.of(party))
                || !submitted.getUserId().equals(user) || !submitted.getCommands(0).hasExercise()) return Optional.empty();
        var exercise=submitted.getCommands(0).getExercise();
        if(!exercise.getTemplateId().equals(id("SourceCheckpoint")) || !exercise.getContractId().equals(commit.getContractId())
                || !exercise.getChoice().equals("CommitBatch") || !sameArgument(exercise.getChoiceArgument(),commit.getChoiceArgument())) return Optional.empty();
        if(!commit.getChoiceArgument().hasRecord()) return Optional.empty();
        var args=fields(commit.getChoiceArgument().getRecord(),Set.of("items","scanPhase","nextToken","complete"));
        if(!args.get("items").hasList() || !args.get("complete").hasBool()) return Optional.empty();
        var observations=new ArrayList<SourceObservation>();
        for(var value:args.get("items").getList().getElementsList()) {
            if(!value.hasRecord()) return Optional.empty();observations.add(observation(value.getRecord()));
        }
        if(observations.size()>50) return Optional.empty();
        var after=checkpoint(creates); if(after.isEmpty()) return Optional.empty();var state=after.get();
        String token=text(args.get("nextToken")),phase=constructor(args.get("scanPhase"));boolean complete=args.get("complete").getBool();
        long generation=expected.before().inProgress()?expected.before().generation():expected.before().generation()+1;
        if(state.cid.equals(commit.getContractId()) || state.generation!=generation || !state.token.equals(token)
                || state.progress==complete || !state.phase.equals(phase) || (complete && !token.isEmpty())
                || (!complete && (token.isEmpty() || token.equals(expected.before().token())))
                || (complete && phase.equals("FullSweep") && (state.full!=generation || state.overlaps!=0))) return Optional.empty();
        // Verify created item effects from this transaction, never current ACS (items may since be overwritten).
        var effects=stored(creates);
        var preItemsRows=active(proofBegin,"SourceObservationCredential");
        var preItems=stored(preItemsRows);
        int required=0;
        for(var observation:observations) {
            var old=preItems.get(observation.number());
            var effect=effects.get(observation.number());
            if(old!=null && old.observation().kind()!=observation.kind()) return Optional.empty();
            if(old!=null && old.observation().fingerprint().equals(observation.fingerprint())) {
                if(effect!=null) return Optional.empty();
                continue;
            }
            required++;
            if(effect==null || !effect.observation().equals(observation)
                    || effect.version()!=(old==null?1:old.version()+1)
                    || !effect.fingerprint().equals(SourceCatalogueDigest.digest(observation(observation).getRecord(),
                        old==null?1:old.version()+1,old==null?null:old.fingerprint()))) return Optional.empty();
            if(old!=null) {
                var created=creates.stream().filter(e->e.getTemplateId().equals(id("SourceObservationCredential")))
                        .filter(e->{try{return observation(IntakeLedger.field(e.getCreateArguments(),"observation").getRecord()).number()==observation.number();}
                            catch(IOException failure){return false;}}).findFirst().orElseThrow();
                // Reached only when old!=null, so this credential is a REVISION and its version is
                // at least 2. The Daml ensure clause therefore REQUIRES Some here, elision cannot
                // apply, and a missing label is a genuine malformed-evidence case: keep it
                // fail-closed rather than downgrading it to a silent Optional.empty().
                var previous=IntakeLedger.field(created.getCreateArguments(),"previousDigest");
                String digest=old.fingerprint();
                if(!previous.hasOptional() || !previous.getOptional().hasValue()
                        || !text(previous.getOptional().getValue()).equals(digest)) return Optional.empty();
            }
        }
        if(effects.size()!=required) return Optional.empty();
        var preRows=active(proofBegin,"SourceCheckpoint");
        var preOptional=checkpoint(preRows);
        if(preOptional.isEmpty()) return Optional.empty();
        var pre=preOptional.get();
        if(!pre.checkpoint().equals(expected.before())) return Optional.empty();
        long high=pre.high;
        for(var observation:observations) high=Math.max(high,observation.number());
        String scanPreimage="("+SourceCatalogueDigest.text(pre.progress?pre.fingerprint:"")+",["
                +String.join(",",observations.stream().map(o->{try{return SourceCatalogueDigest.text(
                        SourceCatalogueDigest.digest(observation(o).getRecord()));}catch(IOException e){throw new IllegalArgumentException();}}).toList())+"])";
        if(state.high!=high || !state.fingerprint.equals(SourceObservation.hash(scanPreimage))
                || state.full!=(complete && phase.equals("FullSweep")?generation:pre.full)
                || state.overlaps!=(complete?(phase.equals("FullSweep")?0:pre.overlaps+1):pre.overlaps)
                || (pre.progress && !phase.equals(pre.phase))) return Optional.empty();
        var reconstructed=new JavaSourceIngestion.Batch(pre.checkpoint(),
                new JavaSourceIngestion.Page(observations,token,complete),tx.getCommandId());
        // Consumed generation/token were decoded from authoritative ACS at the journaled begin offset.
        return reconstructed.equals(expected)?Optional.of(new JavaSourceIngestion.Proof(reconstructed)):Optional.empty();
    }
    public void close() {if(channel!=null) channel.shutdownNow();}
}
