// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** One-request-at-a-time opener. No votes, resolution, discovery expansion or LLM calls. */
public final class Intake {
    public record Request(String cid, String opener, String runId, String roundId,
                          String sourceKey, long windowSeconds, long baseVersion) {
        public Request {
            if (cid == null || cid.isBlank() || opener == null || opener.isBlank()
                    || runId == null || runId.isBlank() || roundId == null || roundId.isBlank()
                    || sourceKey == null || sourceKey.isBlank()
                    || windowSeconds < 1 || windowSeconds > 86400 || baseVersion < 0)
                throw new IllegalArgumentException("BLOCKED: invalid intake request");
        }
    }
    public interface Transport {
        List<Request> requests() throws IOException;
        boolean proof(Request request, IntakePlan plan) throws IOException;
        void submit(Request request, IntakePlan plan) throws IOException;
        default IntakePlan plan(Request request,Bytes bytes) throws IOException {
            var source=IntakeSources.sources().stream().filter(s->s.sourceKey().equals(request.sourceKey())).findFirst().orElseThrow();
            return source.agendaConstructor()==IntakeSource.AgendaConstructor.Grant
                    ?new IntakePlan(source,request.roundId(),bytes.fetch(source)):new IntakePlan(source,request.roundId());
        }
    }
    static final class PreTransmission extends IOException {
        PreTransmission(String message, Throwable cause) { super(message, cause); }
    }
    static final class Rejected extends IOException {
        Rejected(String message, Throwable cause) { super(message,cause); }
    }
    @FunctionalInterface public interface Bytes { byte[] fetch(IntakeSource source) throws IOException; }
    private final Transport ledger;
    private final Bytes bytes;
    private boolean uncertain;
    public Intake(Transport ledger, Bytes bytes) { this.ledger = ledger; this.bytes = bytes; }

    public String step() throws IOException {
        var requests = ledger.requests();
        if (requests.isEmpty()) return "idle";
        if (requests.size() != 1) throw new IOException("BLOCKED: exactly one intake request required");
        Request r = requests.getFirst();
        var plan = ledger.plan(r,bytes);
        if (ledger.proof(r, plan)) { uncertain=false; return "reconciled " + plan.commandId(); }
        if (uncertain) throw new IOException("BLOCKED: uncertain submission without ledger proof; no resubmission");
        // Ledger bridge computes closesAt from Daml getTime in the transaction.
        // Latch before transmission: even a lost response must never trigger a blind retry.
        uncertain = true;
        try { ledger.submit(r, plan); }
        catch (PreTransmission failure) {
            uncertain = false;
            throw failure;
        }
        catch (Rejected failure) {
            uncertain = false;
            throw failure;
        }
        catch (IOException failure) {
            if (ledger.proof(r, plan)) { uncertain=false; return "reconciled " + plan.commandId(); }
            throw new IOException("BLOCKED: uncertain intake submission; reconciliation required", failure);
        }
        if (!ledger.proof(r, plan)) throw new IOException("BLOCKED: submission returned without matching ledger proof");
        uncertain = false;
        return "opened " + plan.commandId() + " evidence=" + plan.evidence();
    }
    @FunctionalInterface interface Pause { void sleep(long millis) throws InterruptedException; }
    static void poll(Intake intake,int attempts,long intervalMillis,Pause pause,java.util.function.Consumer<String> log)
            throws IOException,InterruptedException {
        if(attempts<1 || attempts>86400 || intervalMillis<1 || intervalMillis>60000)
            throw new IllegalArgumentException("BLOCKED: bounded polling required");
        String previous=null;
        for(int i=0;i<attempts;i++) {
            String result=intake.step();
            if(!result.equals(previous)) { log.accept(result); previous=result; }
            if(i+1<attempts) pause.sleep(intervalMillis);
        }
    }
    static GitHubSourcePages liveSourcePages() throws IOException {
        return liveSourcePages(IntakeGitHub.configured(System.getenv()).transport());
    }
    static GitHubSourcePages liveSourcePages(GitHubDiscovery.Transport transport) {
        return new GitHubSourcePages(transport,java.time.Clock.systemUTC());
    }
    static final class SourceStatus {
        String error;
        void completed(SourceSweepScheduler.TickOutcome outcome) {
            if(outcome==SourceSweepScheduler.TickOutcome.SUCCEEDED)error=null;
        }
        void failed(Throwable failure,java.util.function.Consumer<String> log) {
            String message="Source discovery paused: "+failure.getMessage();
            if(!message.equals(error))log.accept(message);
            error=message;
        }
    }
    static void pollWithSources(Intake intake,SourceSweepScheduler scheduler,int attempts,long intervalMillis,
                                Pause pause,java.util.function.Consumer<String> log)throws IOException,InterruptedException {
        if(attempts<1 || attempts>86400 || intervalMillis<1 || intervalMillis>60000)
            throw new IllegalArgumentException("bounded polling required");
        String previous=null;
        SourceStatus sourceStatus=new SourceStatus();
        // Separate source worker prevents bounded ledger proof reads from starving agenda polling.
        try(var executor=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            java.util.concurrent.Future<SourceSweepScheduler.TickOutcome> running=null;
            for(int i=0;i<attempts;i++) {
                String result=intake.step();
                if(!result.equals(previous)){log.accept(result);previous=result;}
                if(running==null || running.isDone()) {
                    if(running!=null)try {
                        sourceStatus.completed(running.get());
                    }
                    catch(java.util.concurrent.ExecutionException failure) {
                        sourceStatus.failed(failure.getCause(),log);
                    }
                    running=executor.submit(scheduler::tick);
                }
                if(i+1<attempts)pause.sleep(intervalMillis);
            }
            if(running!=null)try{running.get();}catch(java.util.concurrent.ExecutionException e){throw new IOException("source worker failed",e.getCause());}
        }
    }
    static String discoveryMode(java.util.Map<String,String> environment) {
        String mode=environment.getOrDefault("INTAKE_DISCOVERY_MODE","live");
        if(!java.util.Set.of("live","fixture").contains(mode))
            throw new IllegalArgumentException("INTAKE_DISCOVERY_MODE must be live or explicit fixture");
        return mode;
    }
    static long sourceInterval(java.util.Map<String,String> environment) {
        long interval=Long.parseLong(environment.getOrDefault("INTAKE_SOURCE_INTERVAL_MILLIS","30000"));
        if(interval<30_000 || interval>3_600_000)
            throw new IllegalArgumentException("source interval must be 30000..3600000 milliseconds");
        return interval;
    }
    static Path sourceJournal(Path agendaJournal) throws IOException {
        Path parent=IntakeLedger.validateJournal(agendaJournal);
        Path child=parent.resolve("sources");
        try {
            Files.createDirectory(child,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        } catch(java.nio.file.FileAlreadyExistsException existing) {
            // Existing journals are validated, never repaired or recursively changed.
        }
        IntakeLedger.validateJournal(child);
        if(!Files.getOwner(child,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                .equals(Files.getOwner(parent,java.nio.file.LinkOption.NOFOLLOW_LINKS)))
            throw new IOException("source journal owner differs from agenda journal");
        if(!Files.getPosixFilePermissions(child,java.nio.file.LinkOption.NOFOLLOW_LINKS)
                .equals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")))
            throw new IOException("source journal must have owner-only 0700 permissions");
        return child;
    }
    @FunctionalInterface interface SourceLedgerFactory {
        SourceCatalogueLedger open(int port,String opener,String demoPackage,String user,Path journal);
    }
    static SourceCatalogueLedger openSources(String mode,int port,String opener,String demoPackage,
                                             String user,Path journal,SourceLedgerFactory factory) throws IOException {
        if("fixture".equals(mode)) return null; // Explicit offline mode never constructs a source worker/adapter.
        if(!"live".equals(mode)) throw new IllegalArgumentException("invalid source mode");
        return factory.open(port,opener,demoPackage,user,sourceJournal(journal));
    }
    /** Explicit-lifecycle configuration, so the production entry point and tests share one shape. */
    record LifecycleConfig(int port,String party,String impl,String demo,String governor,String user,
                           Path journal,Path amendmentManifest,String caller,
                           java.util.Map<String,String> environment,java.time.Clock clock) {}
    /**
     * The real adapter set for one explicit lifecycle run. Production builds ledger, GitHub and
     * queue adapters; tests substitute fakes so the actual lifecycle wiring stays under test
     * without a live stack. Delegated adapters are built only when {@link #composition} is called,
     * which FULL never does.
     */
    interface LifecycleAdapters extends AutoCloseable {
        void sweep() throws IOException;
        default boolean catalogueReady() throws IOException { return false; }
        String openCycle() throws IOException;
        default String fullOpenCycle() throws IOException {
            String result;do{result=openCycle();}while(result.equals("opened"));return result;
        }
        /**
         * One self-contained BATCH run over the selected chunk, returning its completed accounting.
         * Only the BATCH lifecycle calls this; FULL and INCREMENTAL never do.
         */
        default IntakeBatchOutcome.Summary batch(IntakeBatchConfig config) throws IOException {
            throw new IOException("batch lifecycle unsupported by these adapters");
        }
        /** Authoritative ledger-derived anchor: catalogue state the FULL run actually created. */
        IntakeLifecycleState.LedgerAnchor anchor();
        /**
         * Highest catalogued source number, ONLY when the catalogue is complete; empty otherwise.
         *
         * <p>This is the candidate INCREMENTAL admission boundary for {@code admit=new}: everything
         * at or below it was already catalogued when the boundary was taken and so belongs to the
         * batches. A LEDGER read, never a GitHub request, so establishing the boundary costs no
         * requests at all.
         *
         * <p>EMPTY means "no boundary can be established yet", never "every source is new". It is
         * empty in three distinct situations, and all three must decline rather than guess: no
         * checkpoint exists at all; a sweep is in progress; or no full generation has completed.
         * The last two matter most, because {@code incrementalStart} runs BEFORE the first
         * {@code sweep()} and a sweep commits page by page in ascending {@code updated} order, so
         * an interrupted sweep leaves a partial catalogue with an arbitrary maximum number.
         * Recording that would pin an immovable boundary that is too LOW, and every uncatalogued
         * proposal above it would then be treated as new, collected, and opened if championed.
         *
         * <p>Delegates to {@code SourceCatalogueLedger.completedHighWater()}, which owns the
         * {@code !inProgress && completedFullGeneration >= 1} test against the ledger checkpoint.
         */
        default java.util.OptionalLong catalogueHighWater() throws IOException {
            return java.util.OptionalLong.empty();
        }
        /**
         * Applies the established admission boundary to the opener cycle.
         *
         * <p>A no-op by default, because only the production adapter set owns a scheduler. The
         * boundary is durable state, so it is read once at start and pushed in here rather than
         * re-read on the hot path.
         */
        default void admissionBoundary(long boundary) { }
        IntakeComposition composition(IntakeActions.Catalogue catalogue) throws IOException;
    }
    @FunctionalInterface interface LifecycleWiring { LifecycleAdapters open(LifecycleConfig config) throws IOException; }

    /**
     * Process-exit seam. Production terminates the JVM with the batch's exit code; tests substitute
     * a recorder, so the exit path itself stays under test without ending the test JVM.
     */
    @FunctionalInterface interface Exit { void code(int status); }
    static final Exit SYSTEM_EXIT = System::exit;

    static boolean explicitLifecycle(String[] args, java.util.Map<String,String> environment) throws Exception {
        return explicitLifecycle(args,environment,Intake::liveAdapters,Thread::sleep,SYSTEM_EXIT);
    }
    static boolean explicitLifecycle(String[] args, java.util.Map<String,String> environment,
            LifecycleWiring wiring, Pause pause) throws Exception {
        return explicitLifecycle(args,environment,wiring,pause,SYSTEM_EXIT);
    }
    static boolean explicitLifecycle(String[] args, java.util.Map<String,String> environment,
            LifecycleWiring wiring, Pause pause, Exit exit) throws Exception {
        var lifecycle = IntakeLifecycle.configured(environment);
        if (lifecycle == IntakeLifecycle.DEFAULT) return false;
        if (args.length < 8 || !(args[0].equals("--integrated-demo") || args[0].equals("--automatic-source")))
            throw new IllegalArgumentException("explicit Intake lifecycle requires --integrated-demo or --automatic-source");
        if (!discoveryMode(environment).equals("live"))
            throw new IllegalArgumentException("explicit lifecycle requires a real source catalogue; fixture source selection remains available with the legacy invocation");
        Path manifest=args[0].equals("--automatic-source") && args.length>8 && !args[8].equals("-")?Path.of(args[8]):null;
        var config=new LifecycleConfig(Integer.parseInt(args[1]),args[2],args[3],args[4],args[5],args[6],
                Path.of(args[7]),manifest,args[0],environment,java.time.Clock.systemUTC());
        // Validated before the adapters open, so a bad kind or index costs no connection.
        var batchConfig=lifecycle==IntakeLifecycle.BATCH?IntakeBatchConfig.configured(environment):null;
        // The BATCH exit code is applied AFTER the try-with-resources block. In production
        // exit.code is System::exit, which never returns, so calling it inside the block would
        // terminate the JVM before adapters.close() ran and leave the opener journal lock and the
        // ledger channel behind. Recording it here and exiting below keeps close strictly first.
        Integer batchExit=null;
        try (var adapters=wiring.open(config)) {
            if (lifecycle == IntakeLifecycle.BATCH) {
                // A batch is self-contained: it neither requires nor writes the FULL checkpoint, so
                // it touches IntakeLifecycleState not at all. Its journal is its own, and finishing
                // a batch never satisfies INCREMENTAL's requireCompleted().
                if (!awaitCatalogue(adapters,environment,pause,System.out::println)) batchExit=4;
                else {
                    var summary=adapters.batch(batchConfig);
                    System.out.println(summary.summaryLine());
                    batchExit=summary.exitCode();
                }
            } else {
                // State is bound to the connected ledger, so it is created after the adapters exist and
                // checked before the catalogue performs any mutation.
                var state=new IntakeLifecycleState(config.journal(),
                        config.party()+"\n"+config.impl()+"\n"+config.demo()+"\n"+config.governor(),adapters.anchor());
                boolean started=lifecycle == IntakeLifecycle.INCREMENTAL;
                // The boundary retry below runs on EVERY cycle while the boundary is still pending,
                // and a catalogue that is legitimately empty keeps it pending indefinitely, so the
                // unchanged "not established" reason was restated once per cycle. The reason is
                // presentation state, so it is deduplicated: the first occurrence prints, an
                // identical immediate repeat is silent, and a CHANGED reason still prints at once.
                // The start narration shares this sink so the reason is stated once per process
                // rather than once by the start and again by the first retry. Startup lines are
                // distinct from each other, so none of them is suppressed. This narrows logging
                // only; the retry itself, and whether a boundary is recorded, are untouched.
                var boundaryNarration=new IntakeLogState();
                java.util.function.Consumer<String> narrate=
                        line->boundaryNarration.observed(line,System.out::println);
                if (started) incrementalStart(state,environment,narrate,adapters);
                else state.beginFull();
                // Whether admit=new still needs its boundary. The start above may legitimately have
                // declined to record one, because incrementalStart runs BEFORE the first sweep and a
                // boundary may only be taken from a COMPLETED catalogue. The sweep below is what
                // makes the catalogue complete, so the boundary is retried after it until it exists.
                // Once it exists this flag is false for the rest of the process and the recorded
                // boundary is never touched again.
                var admitMode=started?IntakeIncrementalAdmit.configured(environment):IntakeIncrementalAdmit.NONE;
                boolean boundaryPending=started && admitMode.admitsByBoundary()
                        && state.recordedBoundary().isEmpty();
                var pendingBoundary=new java.util.concurrent.atomic.AtomicBoolean(boundaryPending);
                IntakeActions.Catalogue catalogue=()->{
                    if (lifecycle==IntakeLifecycle.FULL) adapters.sweep();
                    // The sweep returned, so a full generation has completed and no sweep is in
                    // progress. This is the first moment a trustworthy high-water mark exists on a
                    // cold journal, so retry here rather than waiting for the next process start.
                    if (pendingBoundary.get()
                            && establishAdmissionBoundary(state,admitMode,narrate,adapters))
                        pendingBoundary.set(false);
                    String result=lifecycle==IntakeLifecycle.FULL?adapters.fullOpenCycle():adapters.openCycle();
                    if (result.equals("proof-pending") || result.equals("blocked"))
                        throw new IOException("catalogue opening incomplete: "+result+"; reconcile existing queue before FULL completion");
                    return result;
                };
                if (lifecycle == IntakeLifecycle.FULL) {
                    IntakeComposition.runLifecycle(lifecycle,state,catalogue,pause,sourceInterval(environment),System.out::println);
                } else try (var composition=adapters.composition(catalogue)) {
                    // Plain startup narration: the live INCREMENTAL path previously never said whether
                    // delegated vote registration was active, so a delegation problem stayed silent.
                    System.out.println("Delegated vote registration: "+composition.voteStatus());
                    var voteVisibility=new IntakeLogState();
                    IntakeComposition.runLifecycle(lifecycle,state,()->{
                        try { adapters.sweep(); }
                        catch(IOException failure) { throw new IOException(failure.getMessage(),failure); }
                        var cycle=composition.cycle();
                        // Additive, separate from the terse summary tokens, logged only when changed.
                        if (cycle.votesVisibility()!=null) voteVisibility.observed(cycle.votesVisibility(),System.out::println);
                        else if (cycle.votesFailed()) voteVisibility.observed("[Intake] delegated votes paused: "+cycle.votesFailure(),System.err::println);
                        if (cycle.catalogueFailed()) throw new IOException(cycle.catalogueFailure(),cycle.catalogueCause());
                        return cycle.summary();
                    },pause,sourceInterval(environment),System.out::println);
                }
            }
        }
        if (batchExit!=null) exit.code(batchExit);
        return true;
    }

    /**
     * INCREMENTAL's start gate, replacing the bare {@code requireCompleted()}.
     *
     * <p>WITH a FULL checkpoint the behaviour is unchanged: {@code requireCompleted()} validates the
     * configuration binding and re-verifies the recorded anchor against the connected ledger, and a
     * mismatch still refuses before any mutation. The only addition is the monotone anchor upgrade,
     * which re-records the SAME receipt over a superset of its rounds so receipts adopted from
     * another container (S3 {@code adopted_existing_receipt}) stop failing the second start. A
     * non-monotone candidate is refused, so tampering still fails closed.
     *
     * <p>WITHOUT a FULL checkpoint INCREMENTAL now BOOTSTRAPS instead of refusing. Batches replace
     * the cold FULL: a cold FULL is about 3500 requests and exceeds the 1800 s startup bound, so
     * demanding one after batch runs would mean either a run that cannot finish or a lifecycle that
     * can never start. The bootstrap writes the checkpoint from the ledger's current attested state
     * through the same anchor path FULL uses, including the bound-governor check for an empty
     * anchor. It performs NO catalogue collection and NO opening of its own, so it cannot degrade
     * into an unbounded cold FULL: the work each later cycle does is bounded by the existing
     * request budget, the watermark selector and, for opening, {@code INTAKE_INCREMENTAL_ADMIT}.
     */
    static void incrementalStart(IntakeLifecycleState state,java.util.Map<String,String> environment,
            java.util.function.Consumer<String> log) throws IOException {
        incrementalStart(state,environment,log,null);
    }

    /**
     * The same start gate, additionally establishing the {@code admit=new} admission boundary from
     * the connected ledger's catalogue high-water mark.
     *
     * <p>The boundary is set ONCE, at the first INCREMENTAL start under {@code new} that observes a
     * COMPLETE catalogue, and is then durable and immovable. Timing is the whole semantics, so it
     * is worth stating plainly: a proposal is "new" relative to the catalogue as it stood when the
     * boundary was taken, NOT relative to what the batches actually managed to open. A proposal
     * that already existed at that moment but was never covered by any batch is therefore never
     * opened by {@code new}. That is intended: it is old by this measure and finishing the
     * pre-existing catalogue is the batches' job.
     *
     * <p>COMPLETENESS IS LOAD-BEARING, and this is why the sweep check below is not optional.
     * {@code incrementalStart} runs BEFORE the first {@code adapters.sweep()}, and the sweep
     * commits page by page in ascending {@code updated} order, so an interrupted sweep leaves a
     * PARTIAL catalogue whose maximum number is arbitrary. A boundary taken from that would be too
     * LOW and, being immovable, would stay too low: every uncatalogued old proposal above it would
     * then count as new, be collected, and open if championed. That is the failure direction this
     * mode exists to prevent, so the boundary is taken only from a completed generation with no
     * sweep in progress. The one-way failure claim stated elsewhere, that a wrong boundary can only
     * cause a missed opening and never a wrong one, holds ONLY because of that guard.
     */
    static void incrementalStart(IntakeLifecycleState state,java.util.Map<String,String> environment,
            java.util.function.Consumer<String> log,LifecycleAdapters adapters) throws IOException {
        var admit=IntakeIncrementalAdmit.configured(environment);
        if (!state.checkpointPresent()) {
            // No FULL has ever completed in this journal: adopt the ledger's current state as the
            // checkpoint rather than refusing to start. Bounded: no collection happens here.
            state.bootstrapFromLedger();
            log.accept("[Intake] INCREMENTAL bootstrap: no FULL checkpoint existed, adopted the connected ledger's"
                    + " attested catalogue state as the checkpoint; admit="+admit.key()
                    + (admit.admitsByBoundary()
                        ? "; only proposals created after the admission boundary open, and the pre-existing"
                          + " catalogue remains the batches' job"
                        : "; opening new rounds remains the batches' job"));
            establishAdmissionBoundary(state,admit,log,adapters);
            return;
        }
        state.requireCompleted();
        if (state.upgradeAnchor())
            log.accept("[Intake] INCREMENTAL anchor upgraded: the FULL checkpoint now records every round the"
                    + " connected ledger attests, including rounds adopted from another opener");
        log.accept("[Intake] INCREMENTAL admit="+admit.key());
        establishAdmissionBoundary(state,admit,log,adapters);
    }

    /**
     * Records the admission boundary on first use and reports the one in force.
     *
     * <p>Only {@code admit=new} consults a boundary, so no other mode writes one: switching to
     * {@code none} or {@code all} and back leaves the recorded boundary exactly as it was. This is
     * also the UPGRADE path for a journal whose receipt predates the boundary entirely: no file
     * means no boundary, so the first start under {@code new} writes it.
     *
     * <p>Two conditions must BOTH hold before anything is recorded, and each fails closed by
     * recording nothing rather than by recording a guess:
     *
     * <ul>
     *   <li>the catalogue must report a COMPLETED full generation with no sweep in progress, so the
     *       high-water mark is the real maximum and not the high point of a partial sweep; and</li>
     *   <li>the high-water mark must be positive. An empty catalogue records NOTHING, because
     *       recording 0 would make every catalogued source new and the next cycle would recollect
     *       the whole catalogue.</li>
     * </ul>
     *
     * <p>While no boundary exists, {@code new} admits nothing and costs nothing, which is the same
     * behaviour as {@code none}. That is the safe side to fail to: the cost is a missed opening,
     * recoverable on any later start or sweep, never an unwanted open or a recollection.
     */
    static boolean establishAdmissionBoundary(IntakeLifecycleState state,IntakeIncrementalAdmit admit,
            java.util.function.Consumer<String> log,LifecycleAdapters adapters) throws IOException {
        if (!admit.admitsByBoundary() || adapters==null) return false;
        var existing=state.recordedBoundary();
        if (existing.isPresent()) {
            long boundary=existing.getAsLong();
            log.accept("[Intake] INCREMENTAL admission boundary "+boundary+" (recorded earlier, never moved)");
            adapters.admissionBoundary(boundary);
            return true;
        }
        var highWater=adapters.catalogueHighWater();
        if (highWater.isEmpty()) {
            // The catalogue has not yet completed a full generation, or a sweep is running. Record
            // NOTHING: see the completeness note on this method. The retry after each completed
            // sweep picks this up within the same process, so this is a wait, not a dead end.
            log.accept("[Intake] INCREMENTAL admission boundary not established: catalogue sweep incomplete,"
                    + " so the catalogue high-water mark is not yet the real maximum; nothing new will open"
                    + " until a full sweep completes, and the boundary is then recorded once");
            return false;
        }
        if (highWater.getAsLong()<1) {
            log.accept("[Intake] INCREMENTAL admission boundary not established: the ledger catalogue is empty,"
                    + " so no source can yet be classified as new; nothing new will open until a catalogued"
                    + " source is observed");
            return false;
        }
        long boundary=state.establishBoundary(highWater.getAsLong());
        log.accept("[Intake] INCREMENTAL admission boundary established at proposal number "+boundary
                + " from a completed catalogue sweep: numbers above it are new and may open, numbers at or"
                + " below it are the batches' work");
        adapters.admissionBoundary(boundary);
        return true;
    }

    static boolean awaitCatalogue(LifecycleAdapters adapters,java.util.Map<String,String> environment,
            Pause pause,java.util.function.Consumer<String> log) throws IOException,InterruptedException {
        long budget=Long.parseLong(environment.getOrDefault("INTAKE_BATCH_CATALOGUE_WAIT_MILLIS","600000"));
        if (budget<1 || budget>3600000) throw new IllegalArgumentException("catalogue wait must be 1..3600000 milliseconds");
        while (!adapters.catalogueReady()) {
            if (budget==0) {
                log.accept("[Intake] batch catalogue unavailable: no completed full generation; start up or INCREMENTAL; exit 4");
                return false;
            }
            long interval=Math.min(1000,budget);
            pause.sleep(interval);
            budget-=interval;
        }
        return true;
    }

    /** Production wiring: the real ledger, GitHub and queue adapters. */
    static LifecycleAdapters liveAdapters(LifecycleConfig config) throws IOException {
        var pages=liveSourcePages(IntakeGitHub.configured(config.environment()).transport());
        var collector=SourceEvidenceCollector.configured(config.environment(),config.clock());
        var sources=new SourceCatalogueLedger(config.port(),config.party(),config.impl(),config.demo(),
                config.user(),sourceJournal(config.journal()));
        SourceOpenerLedger opener=null; SourceOpenerQueue queue=null;
        try {
            opener=new SourceOpenerLedger(config.port(),config.party(),config.impl(),config.demo(),
                    config.governor(),config.user(),config.journal());
            queue=new SourceOpenerQueue(config.journal(),opener,SourceOpenerQueue.votingWindow(config.environment()),config.clock());
            // The queue has loaded its validated amendment commitments from the journal; the fresh
            // opener has none. Restore them now, before the anchor is exposed, because proof()
            // needs the commitment to verify an amended round. automaticCycle restores them too,
            // but anchor verification runs first on a restart or a repeat FULL.
            for (var commitment : queue.commitments().entrySet())
                opener.restoreCommitment(commitment.getKey(),commitment.getValue());
            var ingestion=new JavaSourceIngestion(sources,pages,System.out::println);
            // O4: the admission mode is PARSED only when the lifecycle that consults it is running.
            // The mode governs INCREMENTAL alone, so an empty or misspelled value must not stop FULL
            // or BATCH from starting: a strict parse there would fail a run the setting cannot
            // affect. INCREMENTAL still rejects a bad value, and does so before any adapter work,
            // through incrementalStart.
            var scheduler=new SourceOpenerScheduler(collector,opener,queue,config.clock(),SourceOpenerScheduler.callerScope(config.caller()));
            if (IntakeLifecycle.configured(config.environment())==IntakeLifecycle.INCREMENTAL)
                scheduler.admit(IntakeIncrementalAdmit.configured(config.environment()));
            // HISTORICAL OPENING, explicitly opted in. Unconfigured returns null, which leaves the
            // ballot policy and the champion requirement in force everywhere, so an existing
            // deployment is unaffected. When configured, the selection is installed on the scheduler
            // (which consults it BEFORE the collector's champion gate) and the approved decider
            // identity on the opener (which binds it before ProposeAgenda). Both halves are
            // installed together: a selection without an identity would fail closed at opening.
            var historical=HistoricalOpeningConfig.configured(config.environment());
            if (historical!=null) {
                opener.historicalIdentity(historical);
                var cutoff=HistoricalDecisionReplay.configuredCutoff(config.environment());
                // The collector re-establishes eligibility on the snapshot it actually pins, so it
                // needs the same cutoff the selection uses. One value, installed in one place.
                collector.historicalCutoff(cutoff);
                // Share the optional candidate filter with the final evidence re-check.
                // Eligibility remains evidence-bound; an explicit empty filter selects nothing.
                collector.historicalAllowlist(historical.allowlist());
                scheduler.historicalSelection(new HistoricalPolicySelection(
                        collector.historicalSource(),cutoff,historical.allowlist()));
                if (historical.allowlist()!=null && historical.allowlist().isEmpty())
                    System.out.println("[Intake] historical opening configured with an EMPTY approved"
                            +" proposal list; no proposal is historical and no historical round opens");
            }
            final var catalogueSources=sources;
            final var catalogueQueue=queue;
            final var catalogueOpener=opener;
            scheduler.catalogueRouting(collector::historicalCapture,(number,captured) -> {
                var stored=catalogueSources.items(java.util.Set.of(number)).get(number);
                if(stored==null || !stored.observation().state().equals("closed")) return null;
                boolean existing=catalogueOpener.hasRoundOrHistoricalDecision(number)
                        || catalogueQueue.snapshot().stream().anyMatch(row->row.binding().number()==number);
                var observedAt=config.clock().instant();
                var reason=CatalogueLifecycle.route(number,stored.observation(),captured,
                        HistoricalDecisionReplay.configuredCutoff(config.environment()),observedAt,existing,
                        catalogueSources::recordClosedWithoutVote);
                var disposition=CatalogueLifecycle.classify(captured,
                        HistoricalDecisionReplay.configuredCutoff(config.environment()),observedAt,existing);
                System.out.println("[Intake] subject=#"+number+" lifecycle="+disposition.route()
                        +" reason="+(reason==IntakeBatchOutcome.SkipReason.LIFECYCLE_PENDING
                                ?"pending_catalogue_or_history_reconciliation":disposition.reason()));
                return reason;
            });
            return adapters(config,sources,opener,queue,ingestion,scheduler);
        } catch (IOException | RuntimeException failure) {
            closeQuietly(queue); closeQuietly(opener); closeQuietly(sources);
            throw failure;
        }
    }

    private static LifecycleAdapters adapters(LifecycleConfig config,SourceCatalogueLedger sources,
            SourceOpenerLedger opener,SourceOpenerQueue queue,JavaSourceIngestion ingestion,
            SourceOpenerScheduler scheduler) {
        return new LifecycleAdapters() {
            public boolean catalogueReady() throws IOException { return sources.completedGeneration(); }
            public void sweep() throws IOException {
                if (IntakeLifecycle.configured(config.environment())==IntakeLifecycle.INCREMENTAL)
                    ingestion.incrementalCycle();
                else ingestion.completeSweep();
            }
            public String openCycle() throws IOException { return scheduler.automaticCycle(config.amendmentManifest()); }
            public String fullOpenCycle() throws IOException { return scheduler.fullCycle(config.amendmentManifest()); }
            public IntakeBatchOutcome.Summary batch(IntakeBatchConfig batchConfig) throws IOException {
                return batchDriver(config,batchConfig,opener,queue,scheduler).run();
            }
            public IntakeLifecycleState.LedgerAnchor anchor() { return ledgerAnchor(catalogueState(opener,queue)); }
            public java.util.OptionalLong catalogueHighWater() throws IOException {
                // The CATALOGUE's own checkpoint high-water, not a max over inventory(). Two
                // reasons, and the first is a correctness bug the second would not have caught:
                //
                // 1. COMPLETENESS. completedHighWater() returns empty unless a full generation has
                //    completed with no sweep in progress. A max over inventory() cannot know that,
                //    so on a cold journal whose first sweep was interrupted it would happily report
                //    the high point of a PARTIAL catalogue and pin an immovable boundary too low.
                // 2. It is already maintained over every confirmed observation of both kinds, and
                //    is nondecreasing, so it spans the shared issue/PR number sequence by
                //    construction rather than by me joining two inventories.
                //
                // Scope note: the compose intake service runs --integrated-demo, which
                // callerScope maps to Scope.GENERIC (SourceOpenerScheduler.callerScope), so the
                // scheduler narrows with inventory() and never demoInventory(). The checkpoint
                // high-water is therefore the right counterpart; a STATIC_DEMO deployment would
                // narrow to a curated allowlist and must not be given a boundary derived from it,
                // which is why no curated variant is offered here.
                return sources.completedHighWater();
            }
            public void admissionBoundary(long boundary) { scheduler.admissionBoundary(boundary); }
            public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
                return IntakeComposition.configured(config.environment(),config.port(),config.party(),
                        config.impl(),config.governor(),config.user(),config.journal(),catalogue);
            }
            public void close() { closeQuietly(queue); closeQuietly(opener); closeQuietly(sources); }
        };
    }

    /**
     * Production BATCH wiring: the real opener ledger supplies the partition, the real scheduler
     * collects the chunk, the real queue drains it, and delegated votes are restricted to the
     * chunk's rounds.
     *
     * <p>Vote scoping uses CHUNK MEMBERSHIP, resolved through the queue's own bindings, rather than
     * "rounds this process opened". A crash between opening and voting therefore still lets a
     * re-run finish voting for the chunk.
     */
    static IntakeBatchDriver batchDriver(LifecycleConfig config,IntakeBatchConfig batchConfig,
            SourceOpenerLedger opener,SourceOpenerQueue queue,SourceOpenerScheduler scheduler) {
        var catalogue=new IntakeBatchDriver.Catalogue() {
            public List<Long> inventory(String kind) throws IOException { return opener.inventory(kind); }
            public java.util.Map<Long,java.time.Instant> sourceUpdates() throws IOException { return opener.sourceUpdates(); }
            public java.util.Map<Long,Long> milestoneParents() throws IOException { return opener.milestoneParents(); }
            public java.util.Map<Long,SourceOpenerLedger.ParentState> parentStates(java.util.Set<Long> parents)
                    throws IOException { return opener.parentStates(parents); }
        };
        IntakeBatchDriver.ChunkCycle chunk=numbers->
                scheduler.batchCycleOfKind(numbers,config.amendmentManifest(),batchConfig.milestones()).skips();
        var queueView=new IntakeBatchDriver.Queue() {
            public List<SourceOpenerQueue.Row> snapshot() { return queue.snapshot(); }
            public String tick(java.util.Set<String> roundScope) throws IOException { return queue.tickScoped(roundScope); }
            public List<SourceOpenerQueue.Row> identityMismatches() { return queue.identityMismatches(); }
        };
        IntakeBatchDriver.Votes votes=members->{
            if(!batchConfig.milestones() && "true".equals(config.environment().get(HistoricalDecisionReplay.ENABLED))) {
                try(var rpc=new ServiceLedgerRpc(config.port(),config.party(),config.impl())) {
                    var governors=rpc.active("AgendaGovernor").stream()
                            .filter(event->event.getContractId().equals(config.governor())).toList();
                    if(governors.size()!=1) throw new IOException("historical batch governor missing or ambiguous");
                    var electorate=ServiceLedgerValues.parties(governors.getFirst().getCreateArguments(),"permanent");
                    var replay=HistoricalDecisionReplay.configured(config.environment(),rpc,config.party(),config.impl(),
                            electorate,SourceEvidenceCollector.configured(config.environment(),config.clock()),
                            config.clock(),System.out::println,HistoricalDecisionReplay.ledgerPins(rpc,config.party()));
                    String filter=config.environment().get(HistoricalDecisionReplay.PROPOSALS);
                    var allowed=filter==null?null:filter.isBlank()?java.util.Set.<Long>of()
                            :java.util.Set.copyOf(HistoricalDecisionReplay.proposals(filter));
                    var selected=members.stream().filter(number->allowed==null||allowed.contains(number)).sorted().toList();
                    historicalReplaySelected(replay,selected);
                }
            }
            // Round-to-source mapping comes from the queue's persisted bindings, never from parsing
            // the round identifier, so a changed round-ID convention cannot silently change scope.
            var scope=chunkScope(queue,members);
            try (var composition=IntakeComposition.configured(config.environment(),config.party(),
                    config.impl(),config.governor(),config.user(),config.journal(),()->"batch",
                    ()->new DelegatedVoteRpc(config.port(),config.impl()),
                    ()->SourceEvidenceCollector.configured(config.environment(),config.clock()),
                    config.clock(),scope)) {
                System.out.println("Delegated vote registration: "+composition.voteStatus());
                var cycle=composition.cycle();
                if (cycle.votesFailed()) throw new IOException(cycle.votesFailure());
                return composition.lastVoteResult();
            }
        };
        return new IntakeBatchDriver(batchConfig,catalogue,chunk,queueView,votes,System.out::println);
    }

    /** Chunk membership for a discovered round, resolved through the queue's own bindings. */
    static IntakeComposition.TopicScope chunkScope(SourceOpenerQueue queue,java.util.Set<Long> members) {
        var rounds=new java.util.HashMap<String,Long>();
        for (var row : queue.snapshot()) rounds.put(row.binding().roundId(),row.binding().number());
        return topics->new ChunkScopedTopics(topics,roundId->{
            Long number=rounds.get(roundId);
            // An unknown round is out of scope: a batch never votes on a round it cannot attribute.
            return number!=null&&members.contains(number);
        });
    }

    /**
     * Narrow read-only view of the catalogue state used to derive the ledger anchor.
     *
     * <p>Deliberately excludes the catalogued inventory: {@code inventory()} grows as cataloguing
     * proceeds and throws above 50 entries, so an anchor depending on it would both drift and fail
     * on a healthy large catalogue.
     */
    interface CatalogueState {
        List<SourceOpenerQueue.Row> rows();
        /** True when the connected ledger still attests a receipt for this round. */
        boolean attested(SourceOpenerQueue.Binding binding) throws IOException;
        /** True when the governor FULL was bound to is active for this opener on this ledger. */
        boolean governorActive() throws IOException;
    }

    /**
     * Ledger-derived anchor over the rounds FULL actually opened, each identified by its
     * {@code roundId} and the queue's {@code bindingDigest}. Both are stable facts: the digest is a
     * pure function of immutable binding evidence, and a round that was opened stays opened.
     *
     * <p>Chosen over refreshing the receipt after each INCREMENTAL cycle because it needs no extra
     * durable write on the hot path and no second crash window: the receipt stays write-once per
     * FULL run, while the check is recomputed from the ledger on every use.
     *
     * <p>Excluded on purpose: the inventory (grows, and throws above 50), {@code proposalCid}
     * (cleared when a round completes), and rounds opened after FULL (growth is expected). Those
     * are why the previous digest refused a restart after any INCREMENTAL progress.
     */
    static String catalogueAnchor(CatalogueState state) throws IOException {
        var opened=new java.util.TreeSet<String>();
        for (var row : state.rows()) {
            if (row.state()!=SourceOpenerQueue.State.proven_open && row.state()!=SourceOpenerQueue.State.completed) continue;
            opened.add(row.binding().roundId()+"="+SourceOpenerQueue.digest(row.binding()));
        }
        // Recorded verbatim, not hashed: verification needs the individual rounds back in order to
        // re-attest them, and the token stays small because it covers only FULL-time rounds.
        return opened.isEmpty()?"babycdf-anchor-v2:none":"babycdf-anchor-v2:"+String.join(",",opened);
    }

    /** Anchor over the rounds FULL opened: recorded once, re-attested on every later use. */
    static IntakeLifecycleState.LedgerAnchor ledgerAnchor(CatalogueState state) {
        return new IntakeLifecycleState.LedgerAnchor() {
            public String snapshot() throws IOException {
                requireOpenedRoundsStillAttested(state);
                String token=catalogueAnchor(state);
                // An empty anchor records nothing to re-attest later, so it is only sound when the
                // bound governor is actually present on this ledger at FULL completion.
                if (token.endsWith(":none") && !state.governorActive())
                    throw new IOException("cannot complete FULL: no rounds were opened and the bound governor"
                            + " is not active for this opener on the connected ledger");
                return token;
            }
            public void verify(String recorded) throws IOException {
                if (!recorded.startsWith("babycdf-anchor-v2:"))
                    throw new IOException("unrecognized FULL checkpoint anchor format; run INTAKE_LIFECYCLE=full"
                            + " against this ledger; existing state was not reset");
                String body=recorded.substring("babycdf-anchor-v2:".length());
                if (body.equals("none")) {
                    // FULL opened no rounds, so there are no receipts to re-attest. The bound
                    // governor is the stable fact FULL still depended on: a different, restored or
                    // reset ledger that does not expose it to this opener is refused.
                    if (!state.governorActive())
                        throw new IOException("FULL checkpoint recorded no opened rounds and the bound governor"
                                + " is not active for this opener on the connected ledger."
                                + " The journal was produced against different ledger state (restored, cloned or reset stack)."
                                + " Run INTAKE_LIFECYCLE=full against this ledger, or point INCREMENTAL at the matching journal;"
                                + " existing state was not reset");
                    return;
                }
                var current=new java.util.HashMap<String,SourceOpenerQueue.Binding>();
                for (var row : state.rows()) {
                    if (row.state()!=SourceOpenerQueue.State.proven_open && row.state()!=SourceOpenerQueue.State.completed) continue;
                    current.put(row.binding().roundId()+"="+SourceOpenerQueue.digest(row.binding()),row.binding());
                }
                for (String entry : body.split(",",-1)) {
                    var binding=current.get(entry);
                    // Growth since FULL is fine; losing a round FULL opened is not.
                    if (binding==null || !state.attested(binding))
                        throw new IOException("FULL checkpoint does not match the connected ledger: round "
                                + entry.split("=",2)[0] + " recorded as opened by FULL is absent or unattested here."
                                + " The journal was produced against different ledger state (restored, cloned or reset stack)."
                                + " Run INTAKE_LIFECYCLE=full against this ledger, or point INCREMENTAL at the matching journal;"
                                + " existing state was not reset");
                }
            }
        };
    }

    /**
     * Re-verifies, against the connected ledger, that every round recorded as opened still has a
     * receipt, invoking the supplied catalogue attestation. It prefers deadline-bound proof
     * using the persisted deadline and falls back to receipt presence.
     */
    static void requireOpenedRoundsStillAttested(CatalogueState state) throws IOException {
        for (var row : state.rows()) {
            if (row.state()!=SourceOpenerQueue.State.proven_open && row.state()!=SourceOpenerQueue.State.completed) continue;
            if (!state.attested(row.binding()))
                throw new IOException("round "+row.binding().roundId()
                        +" recorded as opened is not attested by the connected ledger;"
                        + " this journal was produced against different ledger state");
        }
    }

    /**
     * Production catalogue view.
     *
     * <p>Attestation prefers the deadline-bound full-proof path: when the queue still holds the
     * round's persisted closing deadline, {@code receiptExists} delegates to
     * {@code SourceOpenerLedger.proof(binding, deadline)}, which verifies the linked action and,
     * for a round whose voting window is still open, the active proposal's subject and its
     * authoritative deadline. Amended rounds additionally need the restored amendment commitment,
     * which {@link #liveAdapters} installs before this view is exposed.
     *
     * <p>Only when no deadline is persisted does it fall back to receipt presence alone, because an
     * active proposal carries no deadline provenance outside the queue and the full path would
     * refuse by design. Either way an {@code IOException} propagates rather than being read as
     * absence: only a genuinely missing receipt means unattested.
     */
    static CatalogueState catalogueState(SourceOpenerLedger opener,SourceOpenerQueue queue) {
        return new CatalogueState() {
            public List<SourceOpenerQueue.Row> rows() { return queue.snapshot(); }
            public boolean attested(SourceOpenerQueue.Binding binding) throws IOException {
                // With the persisted deadline the full proof path runs, including the active
                // proposal's subject and authoritative deadline checks.
                return opener.receiptExists(binding,queue.persistedDeadline(binding.roundId()));
            }
            public boolean governorActive() throws IOException { return opener.governorActive(); }
        };
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource==null) return;
        try { resource.close(); } catch (Exception ignored) { /* adapter close failures must not mask the original fault */ }
    }
    /**
     * Explicitly configured historical replay. Returns true only when it ran, so an unconfigured
     * deployment reaches the normal entry points unchanged. Records attestations and nothing else:
     * it opens no round and assigns no decider identity.
     */
    static boolean historicalReplay(String[] args,java.util.Map<String,String> environment) throws Exception {
        if(args.length==0 || !args[0].equals("--historical-replay"))return false;
        if(!"true".equals(environment.get(HistoricalDecisionReplay.ENABLED)))
            throw new IOException("BLOCKED: historical replay is not enabled");
        if(args.length<8)
            throw new IllegalArgumentException("usage: --historical-replay PORT PARTY IMPL DEMO GOVERNOR USER JOURNAL"
                    +" (requires "+HistoricalDecisionReplay.AUTHORIZATION_CID+", "
                    +HistoricalDecisionReplay.DELEGATE+" and "+HistoricalDecisionReplay.PROPOSALS+")");
        int port=Integer.parseInt(args[1]);String party=args[2],impl=args[3],governor=args[5],user=args[6];
        var clock=java.time.Clock.systemUTC();
        var collector=SourceEvidenceCollector.configured(environment,clock);
        try(var rpc=new ServiceLedgerRpc(port,party,impl)) {
            // The electorate is the pinned governor's own permanent membership, read from the
            // ledger rather than configured, so the attestation observers cannot be widened here.
            var governors=rpc.active("AgendaGovernor").stream()
                    .filter(e->e.getContractId().equals(governor)).toList();
            if(governors.size()!=1)throw new IOException("BLOCKED: pinned governor missing or ambiguous");
            var members=ServiceLedgerValues.parties(governors.getFirst().getCreateArguments(),"permanent");
            // The authoritative current pin comes from the ledger too, not just the electorate:
            // a replayed decision is bound to the round's validated snapshot fingerprint.
            var replay=HistoricalDecisionReplay.configured(environment,rpc,party,impl,members,collector,
                    clock,System.out::println,HistoricalDecisionReplay.ledgerPins(rpc,party));
            if(replay==null)return false;
            List<Long> candidates=List.of();
            if(!environment.containsKey(HistoricalDecisionReplay.PROPOSALS)) {
                try(var catalogue=new SourceCatalogueLedger(port,party,impl,args[4],user,
                        Path.of(args[7]).resolveSibling("historical-catalogue-journal"))) {
                    candidates=catalogue.replayCandidates();
                }
            }
            var selected=HistoricalDecisionReplay.selectedChunk(environment,candidates);
            System.out.println("Historical replay: selected "+selected+"; recorded "+historicalReplaySelected(replay,selected)
                    +" attestation(s); no round opened; advance INTAKE_BATCH_INDEX for the next chunk");
        }
        return true;
    }

    static int historicalReplaySelected(HistoricalDecisionReplay replay,List<Long> selected)throws IOException {
        return replay.selectedStep(selected);
    }

    public static void main(String[] args) throws Exception {
        if (historicalReplay(args,System.getenv())) return;
        if (explicitLifecycle(args,System.getenv())) return;
        if(args.length==10 && args[0].equals("--integrated-demo")) {
            int port=Integer.parseInt(args[1]);String party=args[2],impl=args[3],demo=args[4],governor=args[5],user=args[6];Path journal=Path.of(args[7]);
            int attempts=Integer.parseInt(args[8]);long interval=Long.parseLong(args[9]);if(attempts<1||attempts>86400||interval<1000||interval>60000)throw new IllegalArgumentException("bounded integrated polling required");
            if(!discoveryMode(System.getenv()).equals("live"))throw new IllegalArgumentException("integrated demo requires live discovery; use explicit legacy offline CLI for fixtures");
            var votingWindow=SourceOpenerQueue.votingWindow(System.getenv());
             var pages=liveSourcePages();var collector=SourceEvidenceCollector.configured(System.getenv(),java.time.Clock.systemUTC());
            try(var sources=new SourceCatalogueLedger(port,party,impl,demo,user,sourceJournal(journal));var opener=new SourceOpenerLedger(port,party,impl,demo,governor,user,journal);var queue=new SourceOpenerQueue(journal,opener,votingWindow,java.time.Clock.systemUTC());var executor=java.util.concurrent.Executors.newSingleThreadExecutor()) {
                var sweep=new SourceSweepScheduler(new JavaSourceIngestion(sources,pages,System.out::println),System::nanoTime,sourceInterval(System.getenv()));var automatic=new SourceOpenerScheduler(collector,opener,queue,java.time.Clock.systemUTC(),SourceOpenerScheduler.callerScope(args[0]));
                java.util.concurrent.Future<SourceSweepScheduler.TickOutcome> worker=null;
                var automaticLog=new IntakeLogState();
                // Both independent opener actions are composed here. A delegation problem withholds
                // only Action 2; cataloguing and opening continue unchanged.
                try(var composition=IntakeComposition.configured(System.getenv(),port,party,impl,governor,user,journal,automatic,null)) {
                    System.out.println("Delegated vote registration: "+composition.voteStatus());
                    var voteLog=new IntakeLogState();var voteVisibility=new IntakeLogState();
                    for(int i=0;i<attempts;i++){
                        if(worker==null||worker.isDone()) {if(worker!=null)try{worker.get();}catch(java.util.concurrent.ExecutionException failure){System.err.println("Catalogue paused: "+(failure.getCause() instanceof CredentialDecodeFailure decoded?"credential_decode_"+decoded.reason.name():"source_unavailable"));}worker=executor.submit(sweep::tick);}
                        var cycle=composition.cycle();
                        if(cycle.catalogueFailed())automaticLog.observed("Automatic source rounds paused: "+cycle.catalogueFailure(),System.err::println);
                        else automaticLog.observed(cycle.catalogue(),System.out::println);
                        voteLog.observed(cycle.votesFailed()?"Delegated vote registration paused: "+cycle.votesFailure():cycle.votes(),
                                cycle.votesFailed()?System.err::println:System.out::println);
                        if(cycle.votesVisibility()!=null)voteVisibility.observed(cycle.votesVisibility(),System.out::println);
                        if(i+1<attempts)Thread.sleep(interval);
                    }
                }
            }
            return;
        }
        if((args.length==9||args.length==11) && args[0].equals("--automatic-source")) {
            // Explicit production evidence+credential+queue pipeline; old demo CLI stays unchanged.
            int port=Integer.parseInt(args[1]);String party=args[2],impl=args[3],demo=args[4],governor=args[5],user=args[6];
            Path journal=Path.of(args[7]);Path amendmentManifest=args[8].equals("-")?null:Path.of(args[8]);
             var votingWindow=SourceOpenerQueue.votingWindow(System.getenv());
            var collector=SourceEvidenceCollector.configured(System.getenv(),java.time.Clock.systemUTC());
            try(var opener=new SourceOpenerLedger(port,party,impl,demo,governor,user,journal)) {
                try(var queue=new SourceOpenerQueue(journal,opener,votingWindow,java.time.Clock.systemUTC())) {
                    var scheduler=new SourceOpenerScheduler(collector,opener,queue,java.time.Clock.systemUTC(),SourceOpenerScheduler.callerScope(args[0]));
                    int attempts=args.length==11?Integer.parseInt(args[9]):1;long interval=args.length==11?Long.parseLong(args[10]):30000;
                    if(attempts<1||attempts>10000||interval<30000||interval>3600000)throw new IllegalArgumentException("bounded automatic polling required");
                    // Same composition seam as the integrated path; Action 2 stays optional.
                    try(var composition=IntakeComposition.configured(System.getenv(),port,party,impl,governor,user,journal,scheduler,amendmentManifest)) {
                        System.out.println("Delegated vote registration: "+composition.voteStatus());
                        for(int i=0;i<attempts;i++){
                            var cycle=composition.cycle();
                            System.out.println(cycle.catalogueFailed()?"catalogue paused: "+cycle.catalogueFailure():cycle.catalogue());
                            System.out.println(cycle.votesFailed()?"votes paused: "+cycle.votesFailure():cycle.votes());
                            if(i+1<attempts)Thread.sleep(interval);
                        }
                    }
                }
            }
            return;
        }
        boolean polling=args.length==12 && args[9].equals("--poll");
        if ((!polling && args.length != 9 && !(args.length == 10 && args[9].equals("--retry-rejected"))) || !args[0].equals("--offline-fixture"))
            throw new IllegalArgumentException("usage: --offline-fixture grant-file port opener impl-package demo-package governor-cid user-id existing-journal-directory [--retry-rejected | --poll ATTEMPTS INTERVAL_MILLIS] (polling never enables rejected retry)");
        // This flag pins curated grant bytes only; discovery mode is independent.
        String discoveryMode=discoveryMode(System.getenv());
        long sourceInterval=sourceInterval(System.getenv());
        // Validate live credentials before reading grants or opening any ledger/journal adapter.
        GitHubSourcePages pages=discoveryMode.equals("live")?liveSourcePages():null;
        byte[] grant = Files.readAllBytes(Path.of(args[1]));
        try (var ledger = new IntakeLedger(Integer.parseInt(args[2]), args[3], args[4], args[5], args[6], args[7], Path.of(args[8]))) {
            if(args.length==10) ledger.allowOneRejectedRetry();
            var intake=new Intake(ledger, source -> grant);
            if(discoveryMode.equals("fixture")) {
                System.out.println("Source discovery: explicit offline fixture inventory; not live SourceItems");
                IntakeInventory.startup("fixture",Path.of(args[8]));
                if(polling) poll(intake,Integer.parseInt(args[10]),Long.parseLong(args[11]),Thread::sleep,System.out::println);
                else System.out.println(intake.step());
            } else {
                try(var sources=openSources(discoveryMode,Integer.parseInt(args[2]),args[3],args[5],args[7],
                        Path.of(args[8]),(port,opener,demoPackage,user,journal) ->
                            new SourceCatalogueLedger(port,opener,args[4],demoPackage,user,journal))) {
                    var scheduler=new SourceSweepScheduler(new JavaSourceIngestion(sources,pages,System.out::println),System::nanoTime,sourceInterval);
                    pollWithSources(intake,scheduler,polling?Integer.parseInt(args[10]):1,polling?Long.parseLong(args[11]):1000,Thread::sleep,System.out::println);
                }
            }
        }
    }
}
