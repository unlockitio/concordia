// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.*;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.time.*;
import java.util.*;

/** Durable exact-evidence opener. No ballot, resolution, receipt/head archive or retry API. */
public final class SourceOpenerQueue implements AutoCloseable {
 public enum State { queued,submission_uncertain,proven_open,completed,blocked,opened_elsewhere,opened_elsewhere_diverged }
 public record Binding(String repo,long number,String kind,String credentialCid,long version,String fingerprint,
       String evidenceDigest,String roundId,Instant eventAt,long sourceId,String pinJson,String previousRound,String amendmentOriginal) {}
 public record AmendmentCommitment(String repo,long original,long amending,String originalRound,String originalPin,String amendingPin,String manifestDigest,long evidenceId) {}
 private final Map<String,AmendmentCommitment> amendmentCommitments=new HashMap<>();
 public synchronized void commitAmendment(String round,AmendmentCommitment commitment)throws IOException {
  if(!commitment.repo().equals(SourceEvidenceCollector.REPO)||commitment.original()==commitment.amending()||commitment.evidenceId()<1||commitment.originalRound().isBlank()||!commitment.manifestDigest().matches("[0-9a-f]{64}"))throw new IOException("invalid amendment commitment");
  var old=amendmentCommitments.putIfAbsent(round,commitment);if(old!=null&&!old.equals(commitment))throw new IOException("persisted amendment commitment changed");persist();
 }
 /**
  * How this row's capability was obtained, persisted with the row.
  *
  * <p>{@code ordinary} is a championed capability, openable under the ballot policy.
  * {@code historical_only} is a capability minted ONLY because the champion gate was waived, so the
  * row may open as a historical replay or not at all. A missing value in an older journal loads as
  * {@code ordinary}, which is the pre-existing behaviour and never a historical fallback.
  */
 /** Reason prefix for the liveness hold a historical-only row takes without current evidence. */
 static final String HISTORICAL_EVIDENCE_REQUIRED="historical_evidence_required";
 static final String MILESTONE_HAS_VOTE="milestone already has a vote; comment retained as evidence";
 static final String SUPERSEDED_ROUND_IDENTITY="superseded_round_identity";
 private static long voteRank(Binding b) {
  var m=java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(b.repo()+"/pull/"+b.number())+"/vote/([1-9][0-9]{0,17})(?:/|$)").matcher(b.roundId());
  return m.lookingAt()?Long.parseLong(m.group(1)):0L;
 }
 /**
  * The GitVote creation comment id of an External round, or 0 for every other round. An amendment
  * is a proposal like any other, so its votes are External rounds too.
  */
 static long externalVote(Binding b) {
  String base=b.kind().equals("milestone")?b.repo()+"/issues/"+b.number()+"/comments/"+b.sourceId()
    :b.repo()+"/pull/"+b.number();
  if(!b.roundId().startsWith(base+"/vote/"))return 0L;
  String creation=b.roundId().substring(base.length()+6);
  return creation.matches("[1-9][0-9]{0,17}")?Long.parseLong(creation):0L;
 }
 static boolean external(Binding b){return externalVote(b)>0;}
 private static boolean sameSubject(Binding a,Binding b){return a.repo().equals(b.repo())&&a.kind().equals(b.kind())&&a.number()==b.number();}
 private String superseded(Binding candidate) {
  if(!candidate.kind().equals("proposal")||external(candidate))return null;
  long own=voteRank(candidate);
  for(var other:rows.values()) {
   var b=other.binding();
   if(!b.repo().equals(candidate.repo())||b.number()!=candidate.number()||!b.kind().equals(candidate.kind()))continue;
   long theirs=voteRank(b);
   if(theirs>own)return "later round "+b.roundId();
   if(theirs<own&&other.state()==State.completed)return "prior round "+b.roundId()+" completed";
  }
  return null;
 }
 public enum Origin { ordinary,historical_only }
 public record Row(Binding binding,State state,String reason,Origin origin) {
  public Row(Binding binding,State state,String reason){this(binding,state,reason,Origin.ordinary);}
  public Row {origin=origin==null?Origin.ordinary:origin;}
 }
 public record Proof(String roundId,String bindingDigest,boolean completed,String proposalCid,String closesAt) {
  public Proof(String roundId,String bindingDigest,boolean completed){this(roundId,bindingDigest,completed,"","");}
 }
 public enum ReceiptKind { exact,opened_elsewhere,diverged,identity_mismatch }
 public record Reconciliation(ReceiptKind kind,Proof proof,String reason,String expectedPin,String receiptPin,List<String> identityFields) {
  public Reconciliation(ReceiptKind kind,Proof proof,String reason,String expectedPin,String receiptPin){this(kind,proof,reason,expectedPin,receiptPin,List.of());}
  public Reconciliation {identityFields=List.copyOf(identityFields);}
 }
 public interface Ledger {
  default Optional<Reconciliation> classify(Binding binding,Optional<Instant> deadline)throws IOException {
   return proof(binding,deadline).map(p->new Reconciliation(ReceiptKind.exact,p,"","",""));
  }
  /** Must attest active receipt plus linked action (historical if needed), never proposal alone. */
  Optional<Proof> proof(Binding binding)throws IOException;
  default Optional<Proof> proof(Binding binding,Optional<Instant> expectedDeadline)throws IOException{return proof(binding);}
  /** Coherent bounded active proposal scan, retained for diagnostic callers. */
  boolean anyActiveRound()throws IOException;
  default boolean milestoneAlreadyOpened(Binding binding)throws IOException {throw new IOException("milestone receipt query unsupported");}
  /** Exact active registered credential and predecessor/head checks, never silently substitute. */
  void validate(Binding binding)throws IOException;
   default void validateWindow(Binding binding,Instant deadline)throws IOException {}
   /**
    * Whether the caller currently holds re-established historical intent for this round.
    *
    * <p>Default false, so a generic Ledger implementation can never make a historical-only row
    * openable by omission. Origin metadata is not authorization: the intent must be held now.
    */
   default boolean historicalIntentHeld(String roundId){return false;}
  default Binding prepare(Binding binding)throws IOException{return binding;}
  /** Exactly one submission; caller durably latched uncertainty before invoking. */
  void open(Binding binding,int windowSeconds)throws IOException;
  default void openAt(Binding binding,Instant deadline)throws IOException {throw new IOException("absolute deadline submission unsupported");}
  /** Opens one External round; an empty close time is a source vote that is still active. */
  default ExternalDispatch prepareExternal(Binding b,Optional<Instant> close)throws IOException {
    validate(b);
    return ()->openExternal(b,close);
   }
   default void openExternal(Binding binding,Optional<Instant> sourceClosedAt)throws IOException {throw new IOException("external submission unsupported");}
 }
 static final class DefiniteExternalRejection extends IOException { }
  @FunctionalInterface interface ExternalDispatch { void submit()throws IOException; }
  private static final ObjectMapper JSON=new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
   .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
   .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
 private final Path root;private final Ledger ledger;
 private final FileChannel lockChannel;private final java.nio.channels.FileLock lock;
 private final LinkedHashMap<String,Row> rows=new LinkedHashMap<>();
 private final Set<String> verifiedThisProcess=new HashSet<>();
  void withdrawVerification(long number){for(var row:rows.values())if(row.binding().number()==number)verifiedThisProcess.remove(row.binding().roundId());}
  void withdrawExternal(long number){for(var row:rows.values())if(row.binding().number()==number&&external(row.binding()))verifiedThisProcess.remove(row.binding().roundId());}
 static final String SOURCE_VOTE_CANCELLED="source_vote_cancelled";
  synchronized boolean cancelQueuedExternal(String id)throws IOException {
   var row=rows.get(id);
   if(row==null||row.state()!=State.queued||!external(row.binding()))return false;
   rows.put(id,new Row(row.binding(),State.blocked,SOURCE_VOTE_CANCELLED,row.origin()));
   verifiedThisProcess.remove(id);
   persist();return true;
  }
  /** Ledger close time per round; for an External round, the source close time, absent while active. */
 private final Map<String,Instant> deadlines=new HashMap<>();
 private final Map<String,Integer> headRetries=new HashMap<>();
 Runnable migrationDurableCheckpoint=()->{};
 private Duration votingWindow=Duration.ofDays(21);
 private Clock clock=Clock.systemUTC();
 private java.util.function.Consumer<String> log=System.out::println;
 public SourceOpenerQueue(Path root,Ledger ledger,Duration window,Clock clock,java.util.function.Consumer<String> log)throws IOException {
  this(root,ledger,window,clock);this.log=Objects.requireNonNull(log);
 }
 private void proven(Row row,Proof proof)throws IOException {
  boolean adopted=row.state()==State.queued;
  boolean recovered=false;
  boolean external=external(row.binding());
  // The ledger's close time is the one fixed at opening. A source vote that closed after its round
  // opened does not change that round, so the ledger value replaces whatever was collected.
  if(external&&!proof.completed()) {
   var actual=proof.closesAt().isEmpty()?null:Instant.parse(proof.closesAt());
   if(row.state()==State.proven_open&&!Objects.equals(actual,deadlines.get(row.binding().roundId())))throw new IOException("external round close time changed after opening");
   recovered=!Objects.equals(actual,actual==null?deadlines.remove(row.binding().roundId()):deadlines.put(row.binding().roundId(),actual));
  }
  else if(!proof.closesAt().isEmpty()){
   Instant actual;
   try{actual=Instant.parse(proof.closesAt());if(!actual.equals(actual.truncatedTo(java.time.temporal.ChronoUnit.MICROS)))throw new IllegalArgumentException();}catch(RuntimeException invalid){throw new IOException("invalid authoritative deadline",invalid);}
   Instant expected=deadlines.get(row.binding().roundId());
   if(expected!=null&&!expected.equals(actual))throw new IOException("authoritative deadline mismatch");
   if(expected==null){deadlines.put(row.binding().roundId(),actual);recovered=true;}
  }
  State next=proof.completed()?State.completed:State.proven_open;
  boolean transition=row.state()!=next;
  if(transition)rows.put(row.binding().roundId(),new Row(row.binding(),next,adopted?"adopted_existing_receipt":row.reason(),row.origin()));
  if(transition||recovered)persist();
  if(transition&&adopted)log.accept("[Intake] ALREADY OPEN round="+row.binding().roundId()+" subject="+row.binding().number()+" (adopted existing receipt; not submitted by this process)");
  else if(transition&&external&&!proof.completed()&&!proof.proposalCid().isEmpty())
   log.accept("[Intake] PROVEN external round opened subject="+row.binding().repo()+"/"+row.binding().kind()+"/"+row.binding().number()+" round="+row.binding().roundId()+" proposal="+proof.proposalCid().substring(0,Math.min(18,proof.proposalCid().length()))+" sourceClosedAt="+(proof.closesAt().isEmpty()?"none":proof.closesAt()));
  else if(transition&&!proof.completed()&&!proof.proposalCid().isEmpty()&&!proof.closesAt().isEmpty())
   log.accept("[Intake] PROVEN round opened subject="+row.binding().repo()+"/"+row.binding().kind()+"/"+row.binding().number()+" round="+row.binding().roundId()+" proposal="+proof.proposalCid().substring(0,Math.min(18,proof.proposalCid().length()))+" closesAt="+proof.closesAt());
 }
 public static Duration votingWindow(Map<String,String> environment) {
  String value=environment.getOrDefault("INTAKE_VOTING_WINDOW","21d");
  if(!value.matches("[1-9][0-9]*[hd]"))throw new IllegalArgumentException("INTAKE_VOTING_WINDOW must be positive whole h/d, 1h..365d");
  try {
   long count;
   try{count=Long.parseLong(value.substring(0,value.length()-1));}catch(NumberFormatException invalid){throw new IllegalArgumentException("INTAKE_VOTING_WINDOW overflow",invalid);}
   long hours=Math.multiplyExact(count,value.endsWith("d")?24L:1L);
   if(hours>8760)throw new IllegalArgumentException("INTAKE_VOTING_WINDOW exceeds 365d");
   return Duration.ofHours(hours);
  }catch(ArithmeticException invalid){throw new IllegalArgumentException("INTAKE_VOTING_WINDOW overflow",invalid);}
 }
 public SourceOpenerQueue(Path root,Ledger ledger,Duration window,Clock clock)throws IOException {
  this(checkedRoot(root,window,clock),ledger);
  this.votingWindow=window;this.clock=clock;
 }
 private static Path checkedRoot(Path root,Duration window,Clock clock) {
  Objects.requireNonNull(clock);
  if(window==null||window.compareTo(Duration.ofHours(1))<0||window.compareTo(Duration.ofDays(365))>0||window.getNano()!=0||window.getSeconds()%3600!=0)throw new IllegalArgumentException("voting window must be whole hours, 1h..365d");
  return root;
 }
 public SourceOpenerQueue(Path root,Ledger ledger)throws IOException {
  this.root=IntakeLedger.validateJournal(root);this.ledger=Objects.requireNonNull(ledger);
  lockChannel=FileChannel.open(this.root.resolve("source-opener.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
  try{lock=lockChannel.tryLock();if(lock==null){lockChannel.close();throw new IOException("opener writer already active");}}
  catch(java.nio.channels.OverlappingFileLockException conflict){lockChannel.close();throw new IOException("opener writer already active");}
  catch(IOException|RuntimeException failure){lockChannel.close();throw failure;}
  try{load();}catch(IOException invalid){lock.release();lockChannel.close();throw invalid;}
 }
 public static String digest(Binding binding) {
  return SourceObservation.hash(encode(binding));
 }
 private static String encode(Binding b) {
  try{return JSON.writeValueAsString(List.of(b.repo(),b.number(),b.kind(),b.credentialCid(),b.version(),b.fingerprint(),b.evidenceDigest(),b.roundId(),b.eventAt().toString(),b.sourceId(),b.pinJson(),b.previousRound(),b.amendmentOriginal()));}
  catch(Exception e){throw new IllegalArgumentException("invalid opener binding");}
 }
 private static Binding decode(JsonNode n)throws IOException {
  if(!n.isArray()||n.size()!=13)throw new IOException("invalid opener binding schema");
  for(int i:new int[]{0,2,3,5,6,7,8,10,11,12})if(!n.get(i).isTextual())throw new IOException("invalid binding field type");
  for(int i:new int[]{1,4,9})if(!n.get(i).isIntegralNumber()||!n.get(i).canConvertToLong())throw new IOException("invalid binding integer");
  try {var b=new Binding(n.get(0).textValue(),n.get(1).longValue(),n.get(2).textValue(),n.get(3).textValue(),n.get(4).longValue(),n.get(5).textValue(),n.get(6).textValue(),n.get(7).textValue(),Instant.parse(n.get(8).textValue()),n.get(9).longValue(),n.get(10).textValue(),n.get(11).textValue(),n.get(12).textValue());valid(b);return b;}
  catch(RuntimeException invalid){throw new IOException("invalid opener binding");}
 }
 public void close()throws IOException {lock.release();lockChannel.close();}
 public static final class PinSchemaRejection extends IllegalArgumentException {
  PinSchemaRejection(String rule){super(rule);}
 }
 private static void requirePin(boolean condition,String rule){if(!condition)throw new PinSchemaRejection(rule);}
 private static void valid(Binding b) {
  requirePin(b.repo().equals(SourceEvidenceCollector.REPO),"binding.repository");
  requirePin(b.number()>0&&b.sourceId()>0&&b.version()>0,"binding.positive_identity");
  requirePin(Set.of("proposal","milestone").contains(b.kind()),"binding.kind");
  requirePin(!b.credentialCid().isBlank(),"binding.credential");
  requirePin(b.fingerprint().matches("[0-9a-f]{64}")&&b.evidenceDigest().matches("[0-9a-f]{64}"),"binding.digest");
  requirePin(!b.roundId().isBlank()&&b.roundId().length()<=1024,"binding.round_length");
  requirePin(b.pinJson().length()<=131072,"pin.max_length_131072");
  requirePin(b.previousRound()!=null&&b.amendmentOriginal()!=null,"binding.lineage");
  try{var pin=JSON.readTree(b.pinJson());
   requirePin(pin!=null,"pin.json");
   if(b.kind().equals("milestone")){if(pin.isObject()){
     // The BlockedPin opening policy is available to every milestone, not a fixed issue-number
     // range: the policy itself, the round identity and the lineage below remain enforced.
     requirePin(pin.size()==3&&pin.path("version").isIntegralNumber()&&pin.path("version").asInt()==1&&pin.path("constructor").asText().equals("BlockedPin")&&pin.path("reason").isTextual()&&!pin.path("reason").asText().isBlank()&&pin.path("reason").asText().length()<=512&&(b.roundId().equals(b.repo()+"/issues/"+b.number()+"/comments/"+b.sourceId())||(external(b)&&b.previousRound().isEmpty())||(!b.previousRound().isEmpty()&&b.roundId().equals(b.repo()+"/issues/"+b.number()+"/comments/"+b.sourceId()+"/retry/"+SourceObservation.hash(b.previousRound())))),"milestone.blocked_pin");return;
    }
    requirePin(pin.isArray()&&pin.size()==4,"milestone.tuple");
    requirePin(pin.get(0).asText().matches("[0-9a-f]{40}"),"milestone.delivery_commit");
    requirePin(pin.get(1).asText().equals(b.evidenceDigest()),"milestone.issue_digest");
    requirePin(pin.get(2).isIntegralNumber()&&pin.get(2).asLong()==b.sourceId(),"milestone.source_id");
    try{requirePin(Instant.parse(pin.get(3).asText()).equals(b.eventAt()),"milestone.event_at");}
    catch(java.time.format.DateTimeParseException invalid){throw new PinSchemaRejection("milestone.event_at");}return;
   }
   requirePin(pin.isArray()&&pin.size()==2,"proposal.tuple");
   requirePin(pin.get(0).isTextual()&&pin.get(0).textValue().matches("[0-9a-f]{40}"),"proposal.head");
   requirePin(pin.get(1).isArray()&&!pin.get(1).isEmpty(),"proposal.files_nonempty");
   var paths=new HashSet<String>();for(var file:pin.get(1)){
    requirePin(file.isArray()&&file.size()==4,"proposal.file_tuple");
    for(var value:file)requirePin(value.isTextual(),"proposal.file_text");
    String path=file.get(0).textValue();
    requirePin(SourceEvidence.safePinPath(path),"proposal.file_path");
    requirePin(paths.add(path),"proposal.unique_paths");
    requirePin(Set.of("added","modified","renamed","changed","copied").contains(file.get(1).textValue()),"proposal.file_status");
    requirePin(file.get(2).textValue().matches("[0-9a-f]{40}"),"proposal.file_blob");
    requirePin(file.get(3).textValue().isEmpty()||SourceEvidence.safePinPath(file.get(3).textValue()),"proposal.previous_path");
   }
  }catch(IOException invalid){throw new PinSchemaRejection("pin.json");}
 }
 private void load()throws IOException {
  Path file=root.resolve("source-opener-v1.json");if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS))return;
  if(Files.isSymbolicLink(file)||Files.size(file)>40_000_000)throw new IOException("unsafe opener journal");
  JsonNode document=JSON.readTree(Files.readAllBytes(file));
  boolean v5=document.isArray()&&document.size()==6&&document.get(0).asText().equals("babycdf-opener/v5");
  boolean v4=v5||(document.isArray()&&document.size()==5&&document.get(0).asText().equals("babycdf-opener/v4"));
  boolean v3=v4||(document.isArray()&&document.size()==4&&document.get(0).asText().equals("babycdf-opener/v3"));
  var loadedOrigins=new HashMap<String,Origin>();
  if(v5) {
   if(!document.get(5).isObject())throw new IOException("invalid capability origin schema");
   var entries=document.get(5).fields();
   while(entries.hasNext()){var e=entries.next();
    if(!e.getValue().isTextual())throw new IOException("invalid capability origin");
    try{loadedOrigins.put(e.getKey(),Origin.valueOf(e.getValue().textValue()));}
    catch(IllegalArgumentException unknown){throw new IOException("unknown capability origin");}}
  }
  if(v4){
   if(!document.get(4).isObject())throw new IOException("invalid head retry schema");
   var retries=document.get(4).fields();while(retries.hasNext()){var e=retries.next();if(!e.getValue().isIntegralNumber()||e.getValue().asInt()<0||e.getValue().asInt()>3)throw new IOException("invalid head retry count");headRetries.put(e.getKey(),e.getValue().asInt());}
  }
  if(!v3&&(!document.isArray()||document.size()!=3||!document.get(0).asText().equals("babycdf-opener/v2")))throw new IOException("legacy/malformed opener journal");
  if(!document.get(1).isArray())throw new IOException("invalid opener rows");
  if(v3){
   if(!document.get(3).isObject())throw new IOException("invalid deadline schema");
   var deadlineEntries=document.get(3).fields();
   while(deadlineEntries.hasNext()){var entry=deadlineEntries.next();
    try{if(!entry.getValue().isTextual())throw new IllegalArgumentException();Instant deadline=Instant.parse(entry.getValue().textValue());if(!deadline.equals(deadline.truncatedTo(java.time.temporal.ChronoUnit.MICROS)))throw new IllegalArgumentException();deadlines.put(entry.getKey(),deadline);}
    catch(RuntimeException invalid){throw new IOException("invalid persisted deadline",invalid);}
   }
  }
  if(!document.get(2).isObject())throw new IOException("invalid amendment commitment schema");
  var entries=document.get(2).fields();while(entries.hasNext()){var e=entries.next();var c=e.getValue();if(!c.isArray()||c.size()!=8)throw new IOException("invalid amendment commitment");for(int i:new int[]{0,3,4,5,6})if(!c.get(i).isTextual())throw new IOException("invalid amendment commitment text");for(int i:new int[]{1,2,7})if(!c.get(i).isIntegralNumber()||!c.get(i).canConvertToLong()||c.get(i).longValue()<1)throw new IOException("invalid amendment commitment integer");if(!c.get(0).asText().equals(SourceEvidenceCollector.REPO)||c.get(1).asLong()==c.get(2).asLong()||c.get(3).asText().isBlank()||!c.get(6).asText().matches("[0-9a-f]{64}")||c.get(4).asText().length()>131072||c.get(5).asText().length()>131072)throw new IOException("invalid amendment commitment identity");amendmentCommitments.put(e.getKey(),new AmendmentCommitment(c.get(0).asText(),c.get(1).asLong(),c.get(2).asLong(),c.get(3).asText(),c.get(4).asText(),c.get(5).asText(),c.get(6).asText(),c.get(7).asLong()));}
  if(document.get(1).size()>10000)throw new IOException("opener queue bound");
  for(var row:document.get(1)){if(!row.isArray()||row.size()!=4||!row.get(1).isTextual()||!row.get(2).isTextual()||!row.get(3).isTextual())throw new IOException("invalid opener row");var b=decode(row.get(0));
   // The capability ORIGIN is restored with the row. An older journal carries none, which loads as
   // ordinary: the pre-existing behaviour, and never a silent historical fallback.
   try{var value=new Row(b,State.valueOf(row.get(1).textValue()),row.get(2).textValue(),
     loadedOrigins.getOrDefault(b.roundId(),Origin.ordinary));
    if(!digest(b).equals(row.get(3).asText())||rows.put(b.roundId(),value)!=null)throw new IOException("conflicting opener journal");}
   catch(IllegalArgumentException bad){throw new IOException("invalid opener state");}}
  if(!rows.keySet().containsAll(deadlines.keySet()))throw new IOException("dangling persisted deadline");
 }
 private void persist()throws IOException {
  var values=new ArrayList<Object>();for(var row:ordered())values.add(List.of(JSON.readTree(encode(row.binding())),row.state().name(),row.reason(),digest(row.binding())));
  var commitments=new TreeMap<String,Object>();for(var e:amendmentCommitments.entrySet()){var c=e.getValue();commitments.put(e.getKey(),List.of(c.repo(),c.original(),c.amending(),c.originalRound(),c.originalPin(),c.amendingPin(),c.manifestDigest(),c.evidenceId()));}
  var deadlineValues=new TreeMap<String,String>();deadlines.forEach((round,deadline)->deadlineValues.put(round,deadline.toString()));
  // Preserve v3 for ordinary single-Intake journals; v4 adds durable contention retries.
  // Older binaries reject new states (and v4) fail-closed. v2/v3 still load here.
  // v5 adds per-row capability ORIGIN. It is written only when some row is historical-only, so an
  // ordinary deployment keeps writing the exact v3/v4 document it wrote before. A v5 journal cannot
  // be downgraded silently: the origin travels with the row it authorises.
  var origins=new TreeMap<String,String>();
  for(var row:ordered())if(row.origin()==Origin.historical_only)origins.put(row.binding().roundId(),row.origin().name());
  byte[] bytes=JSON.writeValueAsBytes(!origins.isEmpty()
    ?List.of("babycdf-opener/v5",values,commitments,deadlineValues,new TreeMap<>(headRetries),origins)
    :headRetries.isEmpty()?List.of("babycdf-opener/v3",values,commitments,deadlineValues)
    :List.of("babycdf-opener/v4",values,commitments,deadlineValues,new TreeMap<>(headRetries)));if(bytes.length>4_000_000)throw new IOException("opener journal bound");
  Path temporary=Files.createTempFile(root,"opener-pending-",".json",java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
  try(var channel=FileChannel.open(temporary,StandardOpenOption.WRITE)){var buffer=java.nio.ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);}
  Path target=root.resolve("source-opener-v1.json");if(Files.isSymbolicLink(target))throw new IOException("unsafe opener journal target");
  Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
  try(var directory=FileChannel.open(root,StandardOpenOption.READ)){directory.force(true);}
 }
 private static boolean sameEvidence(Binding a,Binding b){return new Binding(a.repo(),a.number(),a.kind(),a.credentialCid(),a.version(),a.fingerprint(),a.evidenceDigest(),a.roundId(),a.eventAt(),a.sourceId(),a.pinJson(),b.previousRound(),a.amendmentOriginal()).equals(b);}
 /**
  * One-line rendering of a diagnostic pin. Pins arrive as protobuf text, which spans several lines,
  * and a BlockedPin reason is free text that may itself contain newlines or control characters. A
  * single log record must stay one line so log readers cannot be split or spoofed by source content.
  */
 static String oneLine(String value) {
  if(value==null)return "";
  var out=new StringBuilder(value.length());
  for(int i=0;i<value.length();i++){char c=value.charAt(i);
   switch(c) {
    case '\n' -> out.append("\\n");
    case '\r' -> out.append("\\r");
    case '\t' -> out.append("\\t");
    case '\\' -> out.append("\\\\");
    // C0, DEL, C1 controls and the Unicode line/paragraph separators all break or spoof a log
    // record in common readers, so every one of them is escaped rather than emitted.
    default -> {if(c<0x20||c==0x7f||(c>=0x80&&c<=0x9f)||c=='\u2028'||c=='\u2029')out.append(String.format("\\u%04x",(int)c));else out.append(c);}
   }
  }
  return out.toString().replaceAll(" {2,}"," ").trim();
 }
 private List<Row> ordered(){return rows.values().stream().sorted(Comparator.comparing((Row r)->r.binding().eventAt()).thenComparingInt(r->r.binding().kind().equals("proposal")?0:1).thenComparing(r->r.binding().repo()).thenComparingLong(r->r.binding().number()).thenComparingLong(r->r.binding().sourceId()).thenComparing(r->r.binding().roundId())).toList();}
 /** Only collector-private Ready capability enters executable queue; public Entry/status cannot. */
 public static final class RoundEvidenceConflict extends IOException {
  RoundEvidenceConflict(String message){super(message);}
 }
 /**
  * A milestone round whose on-ledger predecessor does not match its own lineage. Only that round is
  * blocked with reason {@code milestone_lineage_mismatch}; it is never fatal for the queue, so one
  * corrupted head cannot stop every other row from opening.
  */
 public static final class LineageMismatch extends IOException {
  public LineageMismatch(String message){super(message);}
 }
 /** A ledger read failed, so nothing was learned about the round. Never raised by a submission. */
 static final class LedgerUnavailable extends IOException {
  LedgerUnavailable(String message){super(message);}
 }
 /** The ledger holds contradictory votes for one milestone, unlike a read that merely failed. */
 static final class MilestoneConflict extends IOException {
  MilestoneConflict(String message){super(message);}
 }
 /** A blocked row that still needs attention, unlike a cancelled, replaced or redundant one. */
 static boolean needsAttention(Row row) {
  return row.state()==State.blocked&&!row.reason().equals(SOURCE_VOTE_CANCELLED)&&!row.reason().startsWith(SUPERSEDED_ROUND_IDENTITY)
    &&!row.reason().equals(MILESTONE_HAS_VOTE);
 }
 static List<String> differingFields(Binding a,Binding b) {
  var fields=new ArrayList<String>();
  for(var component:Binding.class.getRecordComponents())try {
   if(!Objects.equals(component.getAccessor().invoke(a),component.getAccessor().invoke(b)))fields.add(component.getName());
  }catch(ReflectiveOperationException impossible){throw new IllegalStateException(impossible);}
  return fields;
 }
 public synchronized void enqueue(SourceEvidenceCollector.Ready ready,Binding binding)throws IOException {
  valid(binding);if(!ready.matches(binding))throw new IOException("collector capability/binding mismatch");verifiedThisProcess.add(binding.roundId());
  if(ready.external()!=external(binding))throw new IOException("collector capability/round identity mismatch");
  var old=rows.get(binding.roundId());if(old!=null){
    // The vote's creation comment identifies an External round; the source around it is revised by
    // every later comment. Before submission the round follows the current source, afterwards the
    // opened round stays exactly as it is.
    if(ready.external()&&old.state()!=State.blocked&&sameSubject(old.binding(),binding)&&old.binding().sourceId()==binding.sourceId()&&old.binding().eventAt().equals(binding.eventAt())) {
     if(old.state()==State.queued&&(!old.binding().equals(binding)||!Objects.equals(deadlines.get(binding.roundId()),ready.sourceClosedAt()))) {
      if(ready.sourceClosedAt()==null)deadlines.remove(binding.roundId());else deadlines.put(binding.roundId(),ready.sourceClosedAt());
      rows.put(binding.roundId(),new Row(binding,State.queued,old.reason(),old.origin()));persist();
     }
     return;
    }
    // SAFE RESUME of a row blocked solely for want of current historical evidence.
    //
    // That block is a liveness hold, not a verdict: nothing was submitted and the evidence simply
    // was not re-established in that cycle. A row may therefore be re-admitted, but ONLY on a
    // genuinely new capability for the EXACT same binding, and only when the capability carries
    // authority NOW: either current held historical intent, or an independently bound CHAMPIONED
    // capability, which needs no exemption at all. The origin may transition
    // historical_only -> ordinary only on that freshly bound championed proof, and the transition
    // happens here, before any submission.
    //
    // Nothing else resumes. Every other blocked reason stays terminal, a changed binding is never
    // requeued, and no stale hint or boolean is trusted: the capability and the ledger are asked
    // afresh. Origin metadata records what a row REQUIRES, never what it is permitted.
    if(old.state()==State.blocked&&old.reason().startsWith(HISTORICAL_EVIDENCE_REQUIRED)) {
     if(!old.binding().equals(binding))return;
     boolean championed=old.origin()!=Origin.historical_only&&ready.championed()&&!ready.historicalOnly();
     boolean historical=ready.historicalOnly()&&ledger.historicalIntentHeld(binding.roundId());
     if(championed||historical) {
      rows.put(binding.roundId(),new Row(binding,State.queued,"",
        championed?Origin.ordinary:Origin.historical_only));persist();return;
     }
     // No current authority: the hold stands, unchanged, and nothing is submitted.
     return;
    }
    if(old.state()==State.blocked&&binding.kind().equals("milestone")&&!deadlines.containsKey(binding.roundId())&&Set.of("blocked_pin","unresolved","incomplete").contains(old.reason())&&old.binding().repo().equals(binding.repo())&&old.binding().number()==binding.number()&&old.binding().sourceId()==binding.sourceId()&&old.binding().eventAt().equals(binding.eventAt())&&old.binding().amendmentOriginal().equals(binding.amendmentOriginal())){
     var policy=JSON.readTree(binding.pinJson());
     if(policy.isObject()&&policy.path("version").asInt()==1&&policy.path("constructor").asText().equals("BlockedPin")){
      byte[] previous=Files.readAllBytes(root.resolve("source-opener-v1.json"));
      Path retained=root.resolve("opening-policy-v1-before-"+SourceObservation.hash(new String(previous,java.nio.charset.StandardCharsets.UTF_8))+".json");
      if(Files.exists(retained,LinkOption.NOFOLLOW_LINKS)){if(Files.isSymbolicLink(retained)||!java.util.Arrays.equals(Files.readAllBytes(retained),previous))throw new IOException("migration history conflict");}
      else{try(var channel=FileChannel.open(retained,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){var buffer=java.nio.ByteBuffer.wrap(previous);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);}}
      try(var directory=FileChannel.open(root,StandardOpenOption.READ)){directory.force(true);}
      migrationDurableCheckpoint.run();
      rows.put(binding.roundId(),new Row(binding,State.queued,"opening_policy:recognized-milestone-comment/v1"));persist();return;
     }
    }
    if(!old.binding().equals(binding)&&!(binding.kind().equals("milestone")&&sameEvidence(old.binding(),binding))) {
     // The collector just contradicted the stored evidence, so it is not confirmed for sending.
     verifiedThisProcess.remove(binding.roundId());
     throw new RoundEvidenceConflict("round evidence conflict: round="+binding.roundId()+" fields="+differingFields(old.binding(),binding));
    }
    return;}
  if(rows.size()>=10000)throw new IOException("opener queue bound");
  // The capability ORIGIN travels with the row. A historical-only capability must stay marked so a
  // later cycle, or a restart, cannot open it under the ballot policy once the intent is gone.
  if(ready.sourceClosedAt()!=null)deadlines.put(binding.roundId(),ready.sourceClosedAt());
  rows.put(binding.roundId(),new Row(binding,State.queued,"",
    ready.historicalOnly()?Origin.historical_only:Origin.ordinary));persist();
 }
 public synchronized void retainEvidence(SourceEvidenceCollector.Batch batch)throws IOException {
  byte[] bytes=batch.manifest();if(bytes.length>2_000_000)throw new IOException("informational evidence bound");
  String hash=SourceEvidence.digest(bytes);Path target=root.resolve("evidence-"+hash+".json");
  if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){if(Files.isSymbolicLink(target)||!Arrays.equals(Files.readAllBytes(target),bytes))throw new IOException("informational evidence conflict");return;}
  long count;try(var files=Files.list(root)){count=files.filter(p->p.getFileName().toString().startsWith("evidence-")).count();}if(count>=10000)throw new IOException("informational evidence inventory bound");
  Path temporary=Files.createTempFile(root,"evidence-pending-",".json");try(var channel=FileChannel.open(temporary,StandardOpenOption.WRITE)){var buffer=java.nio.ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);}Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE);try(var directory=FileChannel.open(root,StandardOpenOption.READ)){directory.force(true);}
 }
 public synchronized void retainBlocked(Binding binding,String category)throws IOException {
  valid(binding);if(!Set.of("blocked_pin","unresolved","incomplete","unproven_amendment").contains(category))throw new IOException("invalid blocked category");
  var old=rows.get(binding.roundId());if(old!=null){if(!old.binding().equals(binding))throw new IOException("blocked evidence conflict");return;}
  rows.put(binding.roundId(),new Row(binding,State.blocked,category));persist();
 }
 public synchronized Map<String,AmendmentCommitment> commitments(){return Map.copyOf(amendmentCommitments);}
 public synchronized List<Row> snapshot(){return List.copyOf(ordered());}
 /** S5 maps these blocked identity collisions to exit 5 without parsing diagnostic logs. */
 public synchronized List<Row> identityMismatches(){return ordered().stream().filter(row->row.state()==State.blocked&&row.reason().equals("identity_mismatch")).toList();}
  SourceCollectionJournal collectionJournal()throws IOException{return new SourceCollectionJournal(root,"source-collection-v1.json");}
 /** Persisted closing deadline for a round, so callers can run the deadline-bound proof path. */
 public synchronized Optional<Instant> persistedDeadline(String roundId){return Optional.ofNullable(deadlines.get(roundId));}
 /** What a head check did to an uncertain milestone round. */
 private enum HeadRetry { unchanged,settled,requeued,blocked }
 private HeadRetry retryHead(Row row)throws IOException {
  if(!row.binding().kind().equals("milestone"))return HeadRetry.unchanged;
  Binding prepared;
  try{prepared=ledger.prepare(row.binding());}
  catch(LineageMismatch mismatch){rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"milestone_lineage_mismatch",row.origin()));persist();return HeadRetry.blocked;}
  if(prepared.equals(row.binding()))return HeadRetry.unchanged;
  if(!sameEvidence(prepared,row.binding()))throw new IOException("prepare altered immutable evidence");
  // The new head may be this very round. Otherwise the earlier submission linked a replaced head
  // and can no longer land, so requeueing it is not a resend.
  if(reconcile(row))return HeadRetry.settled;
  int count=headRetries.getOrDefault(prepared.roundId(),0);
  if(count>=3){rows.put(prepared.roundId(),new Row(row.binding(),State.blocked,"milestone_head_contention",row.origin()));persist();return HeadRetry.blocked;}
  headRetries.put(prepared.roundId(),count+1);
  rows.put(prepared.roundId(),new Row(prepared,State.queued,"",row.origin()));persist();return HeadRetry.requeued;
 }
 private boolean reconcile(Row row)throws IOException {
  var result=ledger.classify(row.binding(),Optional.ofNullable(deadlines.get(row.binding().roundId())));
  if(result.isEmpty())return false;
  var found=result.get();
  switch(found.kind()) {
   case exact -> {
    Optional<Instant> expectedDeadline=Optional.ofNullable(deadlines.get(row.binding().roundId()));
    if(expectedDeadline.isEmpty()&&found.proof()!=null&&!found.proof().closesAt().isEmpty())expectedDeadline=Optional.of(Instant.parse(found.proof().closesAt()));
    var proof=ledger.proof(row.binding(),expectedDeadline);
    if(proof.isEmpty()||!proof.get().roundId().equals(row.binding().roundId())||!proof.get().bindingDigest().equals(digest(row.binding())))throw new IOException("receipt/action binding mismatch");
    proven(row,proof.get());
   }
   case identity_mismatch -> {
    rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"identity_mismatch",row.origin()));persist();
    log.accept("[Intake] IDENTITY MISMATCH round="+row.binding().roundId()+" subject="+row.binding().number()+" fields="+found.identityFields()+" expectedPin="+oneLine(found.expectedPin())+" receiptPin="+oneLine(found.receiptPin()));
   }
   case opened_elsewhere,diverged -> {
    State next=found.kind()==ReceiptKind.diverged?State.opened_elsewhere_diverged:State.opened_elsewhere;
    rows.put(row.binding().roundId(),new Row(row.binding(),next,found.reason(),row.origin()));persist();
    log.accept("[Intake] "+next+" round="+row.binding().roundId()+" reason="+oneLine(found.reason())+" expectedPin="+oneLine(found.expectedPin())+" receiptPin="+oneLine(found.receiptPin()));
   }
  }
  return true;
 }
 /**
  * Scope marker for an unrestricted tick. Reference-compared, never a membership test, so the
  * unrestricted path cannot depend on the contents of any set.
  *
  * <p>Deliberately NOT {@code Set.of()}: that returns a cached singleton, so every caller-supplied
  * empty set would be reference-equal to this marker and an EMPTY chunk scope would silently mean
  * "tick the whole journal". This is a unique instance, so only this constant matches.
  */
 public static final Set<String> ALL_ROUNDS=
   java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(List.of("\u0000all-rounds")));
 /**
  * Unrestricted tick: considers every row in the journal, exactly as before.
  *
  * <p>Delegates to {@link #tickScoped(Set)} with {@link #ALL_ROUNDS}. The scope test there is the pure
  * filter {@code scope==ALL_ROUNDS||scope.contains(roundId)}, whose left branch short-circuits for
  * this call, so FULL and INCREMENTAL take the same path through the same statements as before.
  * This is behavioural identity, not an unchanged method body.
  */
 public synchronized String tick()throws IOException {return tickScoped(ALL_ROUNDS);}
 /**
  * Tick restricted to the supplied rounds.
  *
  * <p>A BATCH run owns only its chunk. An out-of-scope row is left entirely alone: it is neither
  * submitted nor validated nor allowed to raise, so a stale {@code queued} row from an earlier run
  * (whose round is absent from the process-local {@code verifiedThisProcess}) cannot abort a batch
  * that has nothing to do with it.
  */
 public synchronized String tickScoped(Set<String> scope)throws IOException {
  Objects.requireNonNull(scope,"tick scope");
   boolean failed=false,pending=false;var held=new HashSet<String>();
   // A failing native round still fails the tick, but only after every GitVote round was handled.
   Exception nativeFailure=null;boolean nativeStopped=false,headRetry=false;
  for(var row:ordered()) {
   if(!inScope(scope,row.binding().roundId()))continue;
   if(row.state()==State.blocked||row.state()==State.opened_elsewhere||row.state()==State.opened_elsewhere_diverged)continue;
   // A deterministic malformed-evidence failure returns the same bytes on every re-read, so it
  // can only burn the tick budget. Block THIS row and let the remaining rows proceed; genuinely
  // transient IOExceptions still propagate and keep their bounded retry.
  if(row.state()==State.queued||row.state()==State.submission_uncertain) {
   boolean reconciled;
   try{reconciled=reconcile(row);}
   catch(MalformedLedgerEvidence malformed){
    // Never submitted: this row cannot be opened from this evidence, so block it and move on.
    // Already submitted: the submission may have landed, so uncertainty and the no-replay
    // protection are KEPT; only the whole-tick abort is dropped so sibling rows still progress.
    // A GitVote round stays as it is instead, so it can open once the evidence is corrected.
     if(external(row.binding())){unreadable(row,held,malformed);failed=true;}
     else if(row.state()==State.queued){rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"malformed ledger evidence: "+malformed.getMessage(),row.origin()));persist();failed=true;}
     else pending=failed=true;
     continue;
    }
    catch(IOException|RuntimeException unreadable) {
     // One unreadable GitVote round never stops the others. Its receipt may exist, so it is not sent.
     if(!external(row.binding())){held.add(row.binding().roundId());if(nativeFailure==null)nativeFailure=unreadable;continue;}
      unreadable(row,held,unreadable);failed=true;continue;
     }
     if(reconciled){failed|=rows.get(row.binding().roundId()).state()==State.blocked;continue;}
  }
   try{if(row.state()==State.submission_uncertain) {
      var head=retryHead(row);
      if(head!=HeadRetry.unchanged){failed|=rows.get(row.binding().roundId()).state()==State.blocked;continue;}
     }}
   catch(IOException|RuntimeException failure){if(nativeFailure==null)nativeFailure=failure;continue;}
   if(row.state()==State.queued&&row.binding().kind().equals("milestone")&&!external(row.binding())) {
    try {if(ledger.milestoneAlreadyOpened(row.binding())) {rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,MILESTONE_HAS_VOTE));persist();continue;}}
    catch(MilestoneConflict conflict) {rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"milestone receipt reconciliation required"));persist();failed=true;continue;}
    catch(IOException|RuntimeException unavailable) {unreadable(row,held,unavailable);failed=true;continue;}
   }
   try {
    if(row.state()==State.completed){var completedProof=ledger.proof(row.binding(),Optional.ofNullable(deadlines.get(row.binding().roundId())));if(completedProof.isEmpty()||!completedProof.get().roundId().equals(row.binding().roundId())||!completedProof.get().bindingDigest().equals(digest(row.binding())))throw new IOException("completed receipt reset/dangling: reconciliation blocked");continue;}
   if(row.state()==State.queued||row.state()==State.submission_uncertain)continue;
   // Production computes this digest from our binding; retain the guard for generic Ledger implementations.
   var proof=ledger.proof(row.binding(),Optional.ofNullable(deadlines.get(row.binding().roundId())));
   if(proof.isPresent()) {
    var p=proof.get();if(!p.roundId().equals(row.binding().roundId())||!p.bindingDigest().equals(digest(row.binding())))throw new IOException("receipt/action binding mismatch");
    proven(row,p);
     continue;
    }
     if(row.state()==State.proven_open)throw new IOException("opened round has no ledger proof");
     }catch(IOException|RuntimeException unreadable) {
      if(!external(row.binding())){nativeStopped=true;if(nativeFailure==null)nativeFailure=unreadable;continue;}
     unreadable(row,held,unreadable);failed=true;continue;
    }
  }
  // Each submission remains serialized; pending independent subjects do not gate the queue.
  // One tick opens one round, except that every queued External round of the same subject opens
  // with it: sibling source votes are independent and never wait for each other.
  Binding subject=null;boolean opened=false;
   // A row of another subject is passed over, and visited once more only if something failed: the
   // caller stops draining then. Nothing is passed over after a failure, so this always ends.
   var work=new ArrayDeque<Row>();var passedOver=new ArrayList<Row>();
   for(var row:ordered())if(row.state()==State.queued&&inScope(scope,row.binding().roundId())&&!held.contains(row.binding().roundId()))work.add(row);
  while(true) {
     if(work.isEmpty()&&failed){work.addAll(passedOver);passedOver.clear();}
     if(work.isEmpty())break;
     var row=work.removeFirst();
     Binding candidate=row.binding();
     if(nativeStopped&&!external(candidate))continue;
     try {
     if(subject!=null&&!failed&&nativeFailure==null&&(!external(candidate)||!sameSubject(subject,candidate))){passedOver.add(row);continue;}
     String superseded=superseded(candidate);
     if(superseded!=null){rows.put(candidate.roundId(),new Row(candidate,State.blocked,SUPERSEDED_ROUND_IDENTITY+": "+superseded,row.origin()));persist();continue;}
    if(!external(candidate)&&rows.values().stream().anyMatch(other->!other.binding().roundId().equals(candidate.roundId())&&other.binding().repo().equals(candidate.repo())&&other.binding().number()==candidate.number()&&other.binding().kind().equals(candidate.kind())&&(other.state()==State.submission_uncertain||other.state()==State.proven_open||(candidate.kind().equals("milestone")&&other.state()==State.completed))))continue;
   if(!verifiedThisProcess.contains(row.binding().roundId())) {
     if(row.origin()==Origin.historical_only&&!ledger.historicalIntentHeld(row.binding().roundId())) {
      rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,HISTORICAL_EVIDENCE_REQUIRED+": no current proof for this historical-only round",row.origin()));persist();failed=true;continue;
     }
     // Its vote was not re-established this cycle, for example because it was cancelled while queued.
     // It stays unsubmitted and never holds up its siblings.
     if(external(candidate)) {
      log.accept("[Intake] external round not submitted round="+candidate.roundId()+" reason=vote_not_confirmed_this_run");
      continue;
     }
     throw new IOException("queued evidence needs collector revalidation, not deserialized ready trust");
    }
   if(candidate.kind().equals("milestone")&&!external(candidate)) {
    try {
     if(ledger.milestoneAlreadyOpened(candidate)) {rows.put(candidate.roundId(),new Row(candidate,State.blocked,MILESTONE_HAS_VOTE));persist();continue;}
    } catch(MilestoneConflict conflict) {rows.put(candidate.roundId(),new Row(candidate,State.blocked,"milestone receipt reconciliation required"));persist();failed=true;continue;}
     catch(IOException|RuntimeException unavailable) {unreadable(row,held,unavailable);failed=true;continue;}
   }
   Binding prepared;
   try{prepared=ledger.prepare(row.binding());}
   catch(LineageMismatch mismatch){rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"milestone_lineage_mismatch",row.origin()));persist();failed=true;continue;}
   if(!prepared.equals(row.binding())){if(!prepared.kind().equals("milestone")||!sameEvidence(prepared,row.binding()))throw new IOException("prepare altered immutable evidence");rows.put(prepared.roundId(),new Row(prepared,State.queued,"",row.origin()));persist();row=new Row(prepared,State.queued,"",row.origin());}
   // Pre-submit: nothing has been sent for this row, so a failure here is NOT uncertainty.
  // It is blocked, which is the existing vocabulary for "a real opening failure needing
  // remediation", and it terminates this row instead of being retried into the budget.
  // A historical-only row may NEVER open under the ballot policy: its capability exists only
  // because the champion gate was waived. When the process holds no current historical intent for
  // this round, nothing has re-established its eligibility, so the row is BLOCKED here, BEFORE any
  // submission, and waits for a cycle that re-grants the intent from fresh evidence. Blocking
  // pre-submit keeps it out of submission_uncertain, because nothing was sent. Origin metadata is
  // not authorization: it only records that this row requires a current proof.
  if(row.origin()==Origin.historical_only&&!ledger.historicalIntentHeld(row.binding().roundId())) {
   rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,
     HISTORICAL_EVIDENCE_REQUIRED+": no current proof for this historical-only round",
     row.origin()));persist();failed=true;continue;}
  if(external(row.binding())) {
    String id=row.binding().roundId();
    ExternalDispatch dispatch;
    try{dispatch=ledger.prepareExternal(row.binding(),Optional.ofNullable(deadlines.get(id)));}
    catch(IOException|RuntimeException failure){
     log.accept("[Intake] external round="+oneLine(id)+" reason=preparation_failed");failed=true;continue;
    }
    rows.put(id,new Row(row.binding(),State.submission_uncertain,"",row.origin()));persist();
    try{dispatch.submit();}
    catch(DefiniteExternalRejection rejected){
     // Nothing was sent, so the vote stays openable. It needs a fresh confirmation first, which
     // limits it to one dispatch per run.
     verifiedThisProcess.remove(id);
     rows.put(id,new Row(row.binding(),State.queued,"external_submission_rejected",row.origin()));persist();
     log.accept("[Intake] external round="+oneLine(id)+" reason=submission_rejected");failed=true;continue;
    }
    catch(IOException|RuntimeException failure){
     log.accept("[Intake] external round="+oneLine(id)+" reason=dispatch_failed");
    }
    try{if(reconcile(rows.get(id))) {
     var state=rows.get(id).state();
     if(state==State.proven_open||state==State.completed){subject=row.binding();opened=true;}
     else failed|=state==State.blocked;
     continue;
    }}
    catch(IOException|RuntimeException failure){log.accept("[Intake] external round="+oneLine(id)+" reason=reconciliation_failed");}
    log.accept("[Intake] external round="+oneLine(id)+" reason=submission_uncertain");
    pending=true;failed=true;continue;
   }
   try{ledger.validate(row.binding());}catch(LedgerUnavailable unavailable){unreadable(row,held,unavailable);failed=true;continue;}catch(IOException invalid){rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"exact credential/pin/head validation failed",row.origin()));persist();failed=true;continue;}
   boolean newDeadline=!deadlines.containsKey(row.binding().roundId());
    Instant deadline=deadlines.computeIfAbsent(row.binding().roundId(),ignored->clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS).plus(votingWindow));
    if(!clock.instant().isBefore(deadline)){rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"persisted deadline expired; no extension",row.origin()));persist();failed=true;continue;}
    try{ledger.validateWindow(row.binding(),deadline);}
     catch(LedgerUnavailable unavailable){
      // Nothing was sent, so the voting window does not start counting yet.
      if(newDeadline)deadlines.remove(row.binding().roundId());
      unreadable(row,held,unavailable);failed=true;continue;
     }
     catch(IOException invalid){rows.put(row.binding().roundId(),new Row(row.binding(),State.blocked,"renewal_required: primary credentials must cover the persisted closing deadline",row.origin()));persist();failed=true;continue;}
     rows.put(row.binding().roundId(),new Row(row.binding(),State.submission_uncertain,"",row.origin()));persist();
   try{ledger.openAt(row.binding(),deadline);}
    catch(LedgerUnavailable unavailable){
     // openAt reads the ledger before it submits, so this round was not sent.
     if(newDeadline)deadlines.remove(row.binding().roundId());
     rows.put(row.binding().roundId(),new Row(row.binding(),State.queued,"",row.origin()));persist();
     unreadable(row,held,unavailable);failed=true;continue;
    }
    catch(IOException failure){
    if(reconcile(rows.get(row.binding().roundId())))throw failure;
    switch(retryHead(rows.get(row.binding().roundId()))) {
      case requeued -> {headRetry=true;continue;}
      case blocked -> {failed=true;continue;}
      default -> throw failure;
     }
   }
   if(!reconcile(rows.get(row.binding().roundId())))throw new IOException("submission uncertain; authoritative receipt/action proof required");
    var settled=rows.get(row.binding().roundId()).state();
    if(settled!=State.proven_open&&settled!=State.completed){failed|=settled==State.blocked;continue;}
    subject=row.binding();opened=true;
    if(!failed&&nativeFailure==null&&!headRetry)return "opened";
     }catch(IOException|RuntimeException failure) {
       if(external(candidate))throw failure;
       if(nativeFailure==null)nativeFailure=failure;
       nativeStopped|=rows.get(candidate.roundId()).state()==State.submission_uncertain;
     }
   }
   if(nativeFailure instanceof IOException io)throw io;
   if(nativeFailure instanceof RuntimeException runtime)throw runtime;
   if(failed)return pending?"proof-pending":"blocked";
    if(headRetry)return "head-retry";
    if(subject!=null)return opened?"opened":"blocked";
  return rows.values().stream().filter(row->inScope(scope,row.binding().roundId())).anyMatch(row->row.state()==State.submission_uncertain)?"proof-pending":rows.values().stream().filter(row->inScope(scope,row.binding().roundId())).anyMatch(row->row.state()==State.proven_open)?"proven-open":"idle";
 }
 /** Rounds recorded as open or completed whose ledger evidence does not prove it now; changes no row. */
  public synchronized Set<String> unprovenOpen(Set<String> scope) {
   var refused=new HashSet<String>();
   for(var row:ordered())if(scope.contains(row.binding().roundId())&&(row.state()==State.proven_open||row.state()==State.completed))try {
    var proof=ledger.proof(row.binding(),Optional.ofNullable(deadlines.get(row.binding().roundId())));
    if(proof.isEmpty()||!proof.get().roundId().equals(row.binding().roundId())||!proof.get().bindingDigest().equals(digest(row.binding())))
     throw new IOException("opened round has no matching ledger proof");
   }catch(IOException|RuntimeException failure){unreadable(row,refused,failure);}
   return refused;
  }
  private void unreadable(Row row,Set<String> held,Exception failure) {
   held.add(row.binding().roundId());
   log.accept("[Intake] "+(external(row.binding())?"external ":"")+"round="+oneLine(row.binding().roundId())+" reason=ledger_evidence_unreadable cause="+failure.getClass().getSimpleName());
  }
  /**
  * Pure scope filter. {@link #ALL_ROUNDS} short-circuits on identity before any set membership is
  * consulted, so an unrestricted tick behaves exactly as it did before the scope existed.
  */
 private static boolean inScope(Set<String> scope,String roundId){return scope==ALL_ROUNDS||scope.contains(roundId);}
}
