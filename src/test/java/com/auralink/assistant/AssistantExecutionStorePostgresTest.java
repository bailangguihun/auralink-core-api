package com.auralink.assistant;

import static com.auralink.assistant.AssistantExecutionRecords.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Real disposable PostgreSQL; never H2 or production. Each test owns a fresh schema. */
@EnabledIfEnvironmentVariable(named="ASSISTANT_TEST_JDBC_URL",matches="jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/assistant_foundation_test")
class AssistantExecutionStorePostgresTest {
 JdbcTemplate admin,jdbc;String schema;PostgresAssistantStore base;AssistantExecutionStore store;MutableClock clock;
 static final class MutableClock extends Clock {Instant value=Instant.parse("2026-02-01T00:00:00Z");public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return value;}}
 @BeforeEach void setup()throws Exception{
  String url=System.getenv("ASSISTANT_TEST_JDBC_URL"),user=System.getenv("ASSISTANT_TEST_JDBC_USER"),password=System.getenv("ASSISTANT_TEST_JDBC_PASSWORD");admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));schema="s2_execution_"+UUID.randomUUID().toString().replace("-","");admin.execute("CREATE SCHEMA "+schema);var source=new DriverManagerDataSource(url+"?currentSchema="+schema,user,password);jdbc=new JdbcTemplate(source);jdbc.execute("CREATE TABLE catalog_users(id bigint PRIMARY KEY)");jdbc.update("INSERT INTO catalog_users VALUES(1),(2)");jdbc.execute(Files.readString(Path.of("db/postgres/migrations/V014__assistant_records.sql")));jdbc.execute(Files.readString(Path.of("db/postgres/migrations/V016__assistant_storage_controls.sql")));jdbc.execute(Files.readString(Path.of("db/postgres/migrations/V015__assistant_execution.sql")));clock=new MutableClock();base=new PostgresAssistantStore(source,clock,Duration.ofHours(1),4,AssistantStorageTestPolicy.valid());store=new AssistantExecutionStore(source,base,clock,Duration.ofHours(1),4,4,2,1);
 }
 @AfterEach void teardown(){if(admin!=null&&schema!=null)admin.execute("DROP SCHEMA "+schema+" CASCADE");}
 private AssistantRecords.Session session(long owner){return base.createSession(owner,"session-"+UUID.randomUUID(),"test");}
 private Admission command(AssistantRecords.Session s,String key,String text){return command(1,s,key,text);}
 private Admission command(long owner,AssistantRecords.Session s,String key,String text){var branch=base.branch(owner,s.id(),base.session(owner,s.id()).activeBranchId());return new Admission(s.id(),branch.id(),branch.version(),key,text,List.of(),"mock-text",Map.of("configSha256","a".repeat(64),"retrieval",Map.of("artworks",true,"ragflow",false)));}
 private AssistantFailure fail(int status,Runnable r){var e=assertThrows(AssistantFailure.class,r::run);assertEquals(status,e.status());return e;}
 private Run claim(AssistantRecords.Session s){return store.claim(1,s.id(),"worker-1",Duration.ofSeconds(10)).orElseThrow();}
 private Run finish(Run r,String state,String text){return store.complete(1,r.id(),r.fence(),"worker-1",state,text,List.of(),Map.of(),List.of());}
 private Run completed(AssistantRecords.Session s,String key){store.admit(1,command(s,key,"构图参考"));var r=claim(s);store.markDispatch(1,r.id(),r.fence(),"worker-1");return finish(r,"COMPLETED","answer");}
 @Test void timelineDistinguishesDictationFromEarlierTextAndKeepsTheFinalIllustratedAnswer(){
  var session=session(1);
  completed(session,"earlier-text");
  var original=command(session,"voice-input","画面构图");
  var options=new LinkedHashMap<>(original.options());
  options.put("voiceInput",true);
  var voice=new Admission(original.sessionId(),original.branchId(),original.expectedVersion(),
      original.requestKey(),original.text(),original.attachmentIds(),original.modelId(),options);
  var accepted=store.admit(1,voice);
  assertEquals(accepted.run().id(),store.admit(1,voice).run().id());
  fail(409,()->store.admit(1,original));
  var run=claim(session);
  store.checkpoint(1,run.id(),run.fence(),"worker-1",run.sequence(),"### 山峰\n讲解",Map.of("text","### 山峰\n讲解"));
  String illustrated="### 山峰\n![山峰](assistant-crop:1,bbox_2d,100,200,500,700)\n讲解";
  var usage=Map.<String,Object>of("illustration",Map.of("status","COMPLETED","providerReported",Map.of("total_tokens",42)));
  store.complete(1,run.id(),run.fence(),"worker-1","COMPLETED",illustrated,List.of(),usage,List.of());
  var timeline=store.timeline(1,session.id());
  assertEquals(List.of("text","voice"),timeline.stream().filter(row->row.role().equals("USER")).map(Timeline::inputMode).toList());
  assertEquals(illustrated,timeline.stream().filter(row->row.role().equals("ASSISTANT")&&row.body().equals(illustrated)).findFirst().orElseThrow().body());
  assertEquals(usage,store.get(1,run.id()).usage());
 }
 @Test void optionalWebCompatibilityRequiresTheWebCitationMigration()throws java.io.IOException{
  String before=jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid='assistant_citations'::regclass AND conname='assistant_citations_source_type_check'",String.class);
  assertFalse(store.supportsWebCitations());
  assertEquals(before,jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid='assistant_citations'::regclass AND conname='assistant_citations_source_type_check'",String.class));
  // This is the disposable per-test schema, never a runtime migration.
  jdbc.execute(Files.readString(Path.of("db/postgres/migrations/V018__assistant_web_citations.sql")));
  assertTrue(store.supportsWebCitations());
  jdbc.execute("ALTER TABLE assistant_citations DROP CONSTRAINT assistant_citations_source_type_check");
  assertFalse(store.supportsWebCitations());
 }
 @Test void closingMissingChatPreventsLateAdmissionAndPreservesAcceptedResult(){
  var s=session(1);
  var late=command(s,"unconfirmed-chat","original");
  fail(404,()->base.closeUnconfirmedChatRequest(2,"CHAT_EXECUTION",late.requestKey(),s.id()));
  assertEquals("NOT_FOUND",base.resolveRequest(1,"CHAT_EXECUTION",late.requestKey(),s.id()).status());
  assertEquals("CLOSED",base.closeUnconfirmedChatRequest(1,"CHAT_EXECUTION",late.requestKey(),s.id()).status());
  assertEquals("CLOSED",base.closeUnconfirmedChatRequest(1,"CHAT_EXECUTION",late.requestKey(),s.id()).status());
  fail(409,()->store.admit(1,late));
  var next=command(s,"replacement-chat","corrected");
  var accepted=store.admit(1,next);
  var found=base.closeUnconfirmedChatRequest(1,"CHAT_EXECUTION",next.requestKey(),s.id());
  assertEquals("FOUND",found.status());
  assertEquals(accepted.run().id(),found.resultId());
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));
 }
 @Test void sourcePublicationRequiresDispatchAndRejectsLateCancellationOrDeletion(){
  var s=session(1);store.admit(1,command(s,"source-confirm","q"));var r=claim(s);
  var citation=new Citation(UUID.randomUUID(),1,"PLATFORM_ARTWORK",UUID.randomUUID().toString(),"batch:1","public-v1",Map.of("deliveryEvidence","MODEL_STREAM_OBSERVED"),"[]",AssistantArtworkContext.sha("[]"));
  store.savePreparation(1,r.id(),r.fence(),"worker-1",Map.of(),List.of(),Map.of("artworks","AVAILABLE"));
  assertTrue(store.citations(1,r.id()).isEmpty());fail(409,()->store.confirmModelSources(1,r.id(),r.fence(),"worker-1",List.of(citation)));
  store.markDispatch(1,r.id(),r.fence(),"worker-1");store.confirmModelSources(1,r.id(),r.fence(),"worker-1",List.of(citation));
  assertEquals(citation.id(),store.citations(1,r.id()).get(0).id());fail(404,()->store.citations(2,r.id()));
  store.cancel(1,r.id());fail(409,()->store.confirmModelSources(1,r.id(),r.fence(),"worker-1",List.of(citation)));
  base.deleteSession(1,s.id());fail(404,()->store.confirmModelSources(1,r.id(),r.fence(),"worker-1",List.of(citation)));
  assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_citations",Integer.class));
 }
 @Test void admissionIsAtomicAndCanonicalIdentityIncludesModelAndOptions(){var s=session(1);var c=command(s,"accepted-key","question");var a=store.admit(1,c);assertFalse(a.replay());assertTrue(store.admit(1,c).replay());assertEquals(a.run().id(),store.admit(1,c).run().id());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_messages",Integer.class));fail(409,()->store.admit(1,new Admission(c.sessionId(),c.branchId(),c.expectedVersion(),c.requestKey(),c.text(),c.attachmentIds(),"different-model",c.options())));assertEquals("QUEUED",a.run().status());assertEquals(1,a.run().sequence());assertEquals(1,store.context(1,a.run().id(),32).size());}
 @Test void admissionPersistenceFailureLeavesNoAcceptedTurnOrExecution(){var s=session(1);jdbc.execute("CREATE FUNCTION reject_event() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'isolated injected persistence failure'; END $$");jdbc.execute("CREATE TRIGGER injected BEFORE INSERT ON assistant_run_events FOR EACH ROW EXECUTE FUNCTION reject_event()");assertThrows(org.springframework.dao.DataAccessException.class,()->store.admit(1,command(s,"broken-persist","q")));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_messages",Integer.class));assertTrue(store.pendingSessions(10).isEmpty());}
 @Test void twoAccountsCannotReadOrControlAnyExecutionSurface(){var s=session(1);var run=store.admit(1,command(s,"private-run","q")).run();fail(404,()->store.get(2,run.id()));fail(404,()->store.events(2,run.id(),0,10));fail(404,()->store.cancel(2,run.id()));fail(404,()->store.context(2,run.id(),20));fail(404,()->store.citations(2,run.id()));fail(404,()->store.choices(2,run.id()));fail(404,()->store.timeline(2,s.id()));fail(404,()->store.retry(2,run.id(),"private-retry",1,true));assertEquals("QUEUED",store.get(1,run.id()).status());}
 @Test void dispatchIntentIsSingleUseAndExpiredLeaseNeverRequeues(){var s=session(1);var accepted=store.admit(1,command(s,"dispatch-once","q"));var r=claim(s);var sent=store.markDispatch(1,r.id(),r.fence(),"worker-1");assertNotNull(sent.dispatchedAt());fail(409,()->store.markDispatch(1,r.id(),r.fence(),"worker-1"));clock.value=clock.value.plusSeconds(11);assertEquals(1,store.recoverExpired(10));var recovered=store.get(1,r.id());assertEquals("INTERRUPTED",recovered.status());assertTrue(recovered.executionUncertain());assertEquals("DISPATCH_RESULT_UNCERTAIN",recovered.lastError());assertTrue(store.claim(1,s.id(),"worker-2",Duration.ofSeconds(10)).isEmpty());fail(409,()->finish(r,"COMPLETED","late"));assertEquals(accepted.run().id(),store.admit(1,new Admission(s.id(),s.activeBranchId(),0,"dispatch-once","q",List.of(),"mock-text",command(s,"different-key","q").options())).run().id());}
 @Test void expiredBeforeDispatchAlsoStopsWithoutProviderReplay(){var s=session(1);store.admit(1,command(s,"never-dispatched","q"));var r=claim(s);clock.value=clock.value.plusSeconds(11);store.recoverExpired(10);assertFalse(store.get(1,r.id()).executionUncertain());assertEquals("LEASE_EXPIRED_BEFORE_DISPATCH",store.get(1,r.id()).lastError());fail(409,()->store.markDispatch(1,r.id(),r.fence(),"worker-1"));}
 @Test void checkpointsAndCursorRecoveryAreDurableBoundedAndNeverClaim(){var s=session(1);store.admit(1,command(s,"streaming-key","q"));Run r=claim(s);for(int i=0;i<7;i++)r=store.checkpoint(1,r.id(),r.fence(),"worker-1",r.sequence(),"partial"+i,Map.of("delta","分"));var page=store.events(1,r.id(),0,10);assertTrue(page.snapshotRequired());assertEquals("partial6",page.run().checkpoint());assertEquals(4,jdbc.queryForObject("SELECT count(*) FROM assistant_run_events",Integer.class));long seq=r.sequence();assertTrue(store.events(1,r.id(),seq,10).events().isEmpty());Run finalRun=finish(r,"COMPLETED","saved answer");var terminal=store.events(1,r.id(),seq,10).events().get(0);assertEquals("run.state",terminal.type());assertEquals("COMPLETED",terminal.payload().get("state"));assertTrue(finalRun.terminal());assertEquals("saved answer",base.history(1,s.id(),null,false,100).get(1).body());}
 @Test void cancelImmediatelyFencesLateCompletionAndSavesPartial(){var s=session(1);store.admit(1,command(s,"cancel-one","q"));Run r=claim(s);r=store.checkpoint(1,r.id(),r.fence(),"worker-1",r.sequence(),"partial",Map.of("delta","partial"));Run prior=r;var cancelled=store.cancel(1,r.id());assertEquals("CANCELLED",cancelled.status());assertEquals("partial",base.history(1,s.id(),null,false,100).get(1).body());fail(409,()->finish(prior,"COMPLETED","late"));assertEquals(cancelled.id(),store.cancel(1,r.id()).id());}
 @Test void retryForksFromOriginalUserWithoutDuplicatingItOrOldFailedAnswer(){var s=session(1);store.admit(1,command(s,"first-attempt","question"));var r=claim(s);finish(r,"INTERRUPTED","old partial");long version=base.branches(1,s.id()).get(0).version();fail(400,()->store.retry(1,r.id(),"retry-no-ack",version,false));var retry=store.retry(1,r.id(),"retry-accepted",version,true);assertEquals(2,retry.run().attempt());assertEquals(r.id(),retry.run().retryOf());assertNotEquals(r.branchId(),retry.run().branchId());assertEquals(List.of("question"),store.context(1,retry.run().id(),30).stream().map(AssistantRecords.Message::body).toList());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_messages WHERE role='USER'",Integer.class));assertEquals(retry.run().id(),store.retry(1,r.id(),"retry-accepted",version,true).run().id());assertEquals(retry.run().id(),store.replayRetry(1,r.id(),"retry-accepted",version,true).orElseThrow().run().id());assertTrue(store.timeline(1,s.id()).stream().flatMap(t->t.runs().stream()).anyMatch(run->run.id().equals(retry.run().id())));assertFalse(store.timeline(1,s.id()).stream().flatMap(t->t.runs().stream()).anyMatch(run->run.id().equals(r.id())));assertTrue(store.timeline(1,s.id(),null,true).stream().flatMap(t->t.runs().stream()).anyMatch(run->run.id().equals(r.id())));}
 @Test void editedBranchExecutesItsSavedUserAndKeepsOriginalFutureOut(){var s=session(1);var old=completed(s,"edit-source");var b=base.branches(1,s.id()).get(0);var revised=base.reviseMessage(1,s.id(),b.id(),old.inputMessageId(),b.version(),"edit-request","changed");var admission=new Admission(s.id(),revised.id(),revised.version(),"execute-edited","changed",List.of(),"mock-text",Map.of());var r=store.admitEdited(1,admission).run();assertEquals(List.of("changed"),store.context(1,r.id(),32).stream().map(AssistantRecords.Message::body).toList());assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM assistant_messages WHERE role='USER'",Integer.class));assertEquals(r.id(),store.admitEdited(1,admission).run().id());assertEquals(r.id(),store.replayEdited(1,admission).orElseThrow().run().id());fail(409,()->store.replayEdited(1,new Admission(s.id(),revised.id(),revised.version(),"execute-edited","different",List.of(),"mock-text",Map.of())));}
 @Test void queuedSummaryIsCoalescedAndDoesNotBlockNewChat(){var s=session(1);completed(s,"summary-base");var first=store.summary(1,s.id(),s.activeBranchId(),"summary-one","mock-text",Map.of());assertEquals(first.id(),store.summary(1,s.id(),s.activeBranchId(),"summary-two","mock-text",Map.of()).id());fail(409,()->store.summary(1,s.id(),s.activeBranchId(),"summary-model-switch","different-model",Map.of()));var chat=store.admit(1,command(s,"priority-chat","new question"));assertEquals("CANCELLED",store.get(1,first.id()).status());assertEquals(chat.run().id(),claim(s).id());}
 @Test void suspendedSummaryAdmissionKeepsExistingResultsAndAllowsExplicitResume(){var s=session(1);completed(s,"manual-summary-base");Runnable reject=()->{throw new AssistantFailure(503,"ASSISTANT_GENERATION_SUSPENDED","operator paused");};fail(503,()->store.summary(1,s.id(),s.activeBranchId(),"paused-summary","mock-text",Map.of(),3,reject));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_runs WHERE kind='SUMMARY'",Integer.class));Run accepted=store.summary(1,s.id(),s.activeBranchId(),"paused-summary","mock-text",Map.of(),3,()->{});assertEquals(accepted.id(),store.summary(1,s.id(),s.activeBranchId(),"paused-summary","mock-text",Map.of(),3,reject).id());assertEquals(accepted.id(),store.summary(1,s.id(),s.activeBranchId(),"duplicate-summary","mock-text",Map.of(),3,reject).id());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs WHERE kind='SUMMARY'",Integer.class));assertEquals("QUEUED",store.get(1,accepted.id()).status());}
 @Test void manualPauseRestartResumeUsesOneActualLoopbackExecution()throws Exception{
  Path root=Files.createTempDirectory("assistant-pause-fixture");Files.setPosixFilePermissions(root,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));Path marker=root.resolve(AssistantGenerationControl.NAME),token=root.resolve("test-token");Files.writeString(token,"synthetic-internal-token-only");Files.setPosixFilePermissions(token,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
  var posts=new AtomicInteger();var json=new ObjectMapper();String digest="a".repeat(64);
  var server=startLoopbackAssistant(json,digest,posts);
  var p=loopbackProperties(server,token,digest);
  try(var client=new AssistantAiClient(p,json)){
   var control=new AssistantGenerationControl(root);var s=session(1);var command=new AssistantExecutionService.Command(s.activeBranchId(),0,"pause-durable-key","synthetic question",List.of(),"mock-text",Map.of(),List.of());UUID id;
   try(var service=new AssistantExecutionService(store,base,org.mockito.Mockito.mock(AssistantAttachmentService.class),client,null,null,p,json,clock,control::state)){
    id=service.admit(1,s.id(),command).run().id();Files.writeString(marker,AssistantGenerationControl.CONTENT);Files.setPosixFilePermissions(marker,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));service.tick();assertEquals(0,posts.get());assertEquals("QUEUED",store.get(1,id).status());assertEquals(id,service.admit(1,s.id(),command).run().id());assertEquals(0,posts.get());
   }
   try(var resumed=new AssistantExecutionService(store,base,org.mockito.Mockito.mock(AssistantAttachmentService.class),client,null,null,p,json,clock,new AssistantGenerationControl(root)::state)){
    resumed.tick();assertEquals(0,posts.get());assertEquals("QUEUED",store.get(1,id).status());Files.delete(marker);resumed.tick();long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(!store.get(1,id).terminal()&&System.nanoTime()<deadline)Thread.sleep(20);assertEquals("COMPLETED",store.get(1,id).status());assertEquals("synthetic answer",store.get(1,id).checkpoint());assertEquals(1,posts.get());resumed.tick();assertEquals(1,posts.get());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));
   }
  }finally{server.stop(0);try(var paths=Files.walk(root)){for(var path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}}
 }

 @Test void maintenanceDrainPreservesQueuedWorkAcrossRestartAndResumesOnce(@TempDir Path directory) throws Exception {
  var root = Files.createDirectory(directory.resolve("owned"),
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
  var token = Files.createFile(root.resolve("test-token"),
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
  Files.writeString(token, "synthetic-internal-token-only");
  var marker = root.resolve(".assistant-maintenance-drain-v1");
  var posts = new AtomicInteger();
  var json = new ObjectMapper();
  String digest = "a".repeat(64);
  var server = startLoopbackAssistant(json, digest, posts);
  var properties = loopbackProperties(server, token, digest);

  try (var client = new AssistantAiClient(properties, json)) {
   var queuedSession = session(1);
   var unusedSession = session(1);
   var queued = new AssistantExecutionService.Command(queuedSession.activeBranchId(), 0,
       "maintenance-queued", "synthetic question", List.of(), "mock-text", Map.of(), List.of());
   var fresh = new AssistantExecutionService.Command(unusedSession.activeBranchId(), 0,
       "maintenance-new", "new question", List.of(), "mock-text", Map.of(), List.of());
   Run before;
   try (var running = new AssistantExecutionService(store, base,
       org.mockito.Mockito.mock(AssistantAttachmentService.class), client, null, null,
       properties, json, clock, null, new AssistantGenerationControl(root)::state,
       new AssistantMaintenanceDrain(root))) {
    assertEquals("OPEN", running.maintenanceDrainStatus().state().toString());
    before = running.admit(1, queuedSession.id(), queued).run();
    assertEquals("QUEUED", before.status());
    Files.createFile(marker, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(marker, "ArtLIVE Assistant maintenance drain v1\n");
    running.tick();
    assertEquals("DRAINED", running.maintenanceDrainStatus().state().toString());
    assertEquals(before, store.get(1, before.id()));
   }

   try (var restarted = new AssistantExecutionService(store, base,
       org.mockito.Mockito.mock(AssistantAttachmentService.class), client, null, null,
       properties, json, clock, null, new AssistantGenerationControl(root)::state,
       new AssistantMaintenanceDrain(root))) {
    assertEquals("DRAINED", restarted.maintenanceDrainStatus().state().toString());
    assertEquals("ASSISTANT_GENERATION_SUSPENDED",
        fail(503, () -> restarted.admit(1, unusedSession.id(), fresh)).code());
    assertEquals("ASSISTANT_GENERATION_SUSPENDED",
        fail(503, () -> restarted.retrieval(1, unusedSession.id(), fresh)).code());
    var replay = restarted.admit(1, queuedSession.id(), queued);
    assertTrue(replay.replay());
    assertEquals(before.id(), replay.run().id());
    restarted.tick();
    assertEquals(before, store.get(1, before.id()));
    assertEquals(0, posts.get());
    assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM assistant_runs", Integer.class));
    assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM assistant_messages", Integer.class));

    Files.delete(marker);
    assertEquals("OPEN", restarted.maintenanceDrainStatus().state().toString());
    restarted.tick();
    Run completed = awaitTerminal(before.id());
    assertEquals("COMPLETED", completed.status());
    assertEquals("synthetic answer", completed.checkpoint());
    assertEquals(1, posts.get());
    restarted.tick();
    assertEquals(1, posts.get());
    assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM assistant_runs", Integer.class));
   }
  } finally {
   server.stop(0);
  }
 }

 private Run awaitTerminal(UUID id) throws InterruptedException {
  long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
  Run run = store.get(1, id);
  while (!run.terminal() && System.nanoTime() < deadline) {
   Thread.sleep(20);
   run = store.get(1, id);
  }
  return run;
 }

 private static HttpServer startLoopbackAssistant(ObjectMapper json, String digest, AtomicInteger posts)
     throws IOException {
  var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
  server.createContext("/internal/v1/assistant/models", exchange -> {
   byte[] bytes = json.writeValueAsBytes(Map.of("contractVersion", 1, "configSha256", digest,
       "models", List.of(Map.of("id", "mock-text", "enabled", true, "configured", true,
           "capabilities", Map.of("images", false)))));
   exchange.sendResponseHeaders(200, bytes.length);
   try (var out = exchange.getResponseBody()) {
    out.write(bytes);
   }
  });
  server.createContext("/internal/v1/assistant/executions", exchange -> {
   if (exchange.getRequestURI().getPath().endsWith("/cancel")) {
    exchange.sendResponseHeaders(404, -1);
    exchange.close();
    return;
   }
   posts.incrementAndGet();
   exchange.getRequestBody().readAllBytes();
   byte[] bytes = "event: delta\ndata: {\"text\":\"synthetic answer\"}\n\nevent: done\ndata: {}\n\n"
       .getBytes(java.nio.charset.StandardCharsets.UTF_8);
   exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
   exchange.sendResponseHeaders(200, bytes.length);
   try (var out = exchange.getResponseBody()) {
    out.write(bytes);
   }
  });
  server.start();
  return server;
 }

 private static AssistantExecutionProperties loopbackProperties(HttpServer server, Path token, String digest) {
  var properties = new AssistantExecutionProperties();
  properties.setEnabled(true);
  properties.setAiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
  properties.setAllowLoopbackHttp(true);
  properties.setInternalTokenFile(token.toString());
  properties.setExpectedConfigSha256(digest);
  properties.setPollInterval(Duration.ofMillis(50));
  return properties;
 }
 @Test void executingSummaryRemainsExecutingWhenNewChatArrives(){var s=session(1);completed(s,"summary-start");var summary=store.summary(1,s.id(),s.activeBranchId(),"running-summary","mock-text",Map.of());var executing=claim(s);var chat=store.admit(1,command(s,"waiting-chat","new"));assertEquals(summary.id(),executing.id());assertEquals("EXECUTING",store.get(1,executing.id()).status());assertTrue(store.claim(1,s.id(),"other",Duration.ofSeconds(5)).isEmpty());finish(executing,"COMPLETED","summary result");assertEquals(chat.run().id(),claim(s).id());}
 @Test void summaryFailuresRequireExplicitRetryAndKeepSeparateRunAccounting(){var s=session(1);completed(s,"summary-failure-base");var summary=store.summary(1,s.id(),s.activeBranchId(),"failed-summary-one","mock-text",Map.of());var r=claim(s);finish(r,"FAILED","");assertEquals(summary.id(),store.summary(1,s.id(),s.activeBranchId(),"failed-summary-two","mock-text",Map.of()).id());long version=base.branches(1,s.id()).get(0).version();var retried=store.retry(1,r.id(),"summary-explicit-retry",version,true).run();assertEquals("SUMMARY",retried.kind());assertEquals(retried.id(),jdbc.queryForObject("SELECT current_run_id FROM assistant_summaries",UUID.class));assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM assistant_runs WHERE kind='SUMMARY'",Integer.class));}
 @Test void globalAndPerOwnerSlotsAreTransactionallyBounded(){var a=session(1);var b=session(1);var c=session(2);store.admit(1,command(a,"capacity-a","a"));store.admit(1,command(b,"capacity-b","b"));store.admit(2,new Admission(c.id(),c.activeBranchId(),0,"capacity-c","c",List.of(),"mock-text",Map.of()));assertTrue(store.claim(1,a.id(),"w1",Duration.ofSeconds(10)).isPresent());assertTrue(store.claim(1,b.id(),"w2",Duration.ofSeconds(10)).isEmpty());assertTrue(store.claim(2,c.id(),"w3",Duration.ofSeconds(10)).isPresent());assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM assistant_runs WHERE status='EXECUTING'",Integer.class));}
 @Test void deletionClearsNewMetadataAndCardsRevokesSubscriptionsAndBlocksLateWrites(){var s=session(1);store.admit(1,command(s,"delete-active","private"));var r=claim(s);store.savePreparation(1,r.id(),r.fence(),"worker-1",Map.of("privateContext","private"),List.of(),Map.of("ragflow","EMPTY"));base.deleteSession(1,s.id());fail(404,()->store.events(1,r.id(),0,10));fail(404,()->store.complete(1,r.id(),r.fence(),"worker-1","COMPLETED","late",List.of(),Map.of(),List.of()));assertEquals("{}",jdbc.queryForObject("SELECT options::text FROM assistant_runs WHERE id=?",String.class,r.id()));assertEquals("{}",jdbc.queryForObject("SELECT context_manifest::text FROM assistant_runs WHERE id=?",String.class,r.id()));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_run_events",Integer.class));}
 @Test void idempotencyExpiredDeletedAndPayloadConflictsCannotAdmitAgain(){var s=session(1);var c=command(s,"expired-chat-key","q");store.admit(1,c);clock.value=clock.value.plus(Duration.ofHours(2));fail(410,()->store.admit(1,c));fail(409,()->store.admit(1,new Admission(c.sessionId(),c.branchId(),0,c.requestKey(),"different",List.of(),c.modelId(),c.options())));base.deleteSession(1,s.id());fail(410,()->store.admit(1,c));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));}
 @Test void citationsChoicesClassificationAndAtomicChoiceReplayPersist(){var s=session(1);store.admit(1,command(s,"choice-source","构图"));var r=claim(s);var citation=new Citation(UUID.randomUUID(),1,"PLATFORM_ARTWORK",UUID.randomUUID().toString(),"revision-1","public-v1",Map.of("title","待考"),"reference","52367a6622b19f08825e915fad80c542ad4f4c34dbcebad9f5007994b3e39208");var card=new ChoiceCard("direction","选择方向",List.of(new ChoiceOption("a","留白","讨论留白"),new ChoiceOption("b","设色","讨论设色")));store.savePreparation(1,r.id(),r.fence(),"worker-1",Map.of("messageIds",List.of(r.inputMessageId().toString())),List.of(citation),Map.of("artworks","FOUND","ragflow","TIMEOUT"));store.complete(1,r.id(),r.fence(),"worker-1","COMPLETED","answer [C1]",List.of(citation),Map.of("inputTokens",12),List.of(card));assertEquals("TIMEOUT",store.get(1,r.id()).retrieval().get("ragflow"));assertEquals(citation.id(),store.citations(1,r.id()).get(0).id());assertEquals(1,store.choices(1,r.id()).size());var command=command(s,"choice-click","ignored client text");var selected=store.choice(1,r.id(),"direction","a",command);assertEquals(selected.run().id(),store.choice(1,r.id(),"direction","a",command).run().id());assertEquals(selected.run().id(),store.replayChoice(1,r.id(),"direction","a",command).orElseThrow().run().id());fail(409,()->store.choice(1,r.id(),"direction","b",command));assertEquals("讨论留白",store.context(1,selected.run().id(),32).get(2).body());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_interaction_selections",Integer.class));assertEquals("构图规划",store.timeline(1,s.id()).get(0).classification());var label=store.classify(1,s.id(),r.inputMessageId(),"classify-message",1,"灵感构思");assertEquals("USER",label.get("source"));assertEquals(2,label.get("version"));base.deleteSession(1,s.id());fail(410,()->store.replayChoice(1,r.id(),"direction","a",command));fail(409,()->store.replayChoice(1,r.id(),"direction","b",command));}
 @Test void batchesRunDetailsWithoutReturningRunsFromOtherSessions(){
  var owned=session(1);
  store.admit(1,command(owned,"run-details-own","q"));
  var run=claim(owned);
  var card=new ChoiceCard("direction","方向",List.of(new ChoiceOption("a","留白","留白"),new ChoiceOption("b","笔墨","笔墨")));
  store.complete(1,run.id(),run.fence(),"worker-1","COMPLETED","history",List.of(),Map.of(),List.of(card));
  var foreign=session(2);
  var foreignRun=store.admit(2,command(2,foreign,"run-details-other","q")).run();
  var result=store.runDetails(1,owned.id(),List.of(run.id(),foreignRun.id(),UUID.randomUUID()));
  assertEquals(List.of(run.id()),result.stream().map(RunDetails::id).toList());
  assertEquals("COMPLETED",result.get(0).status());
  assertEquals(store.choices(1,run.id()),result.get(0).choices());
  fail(404,()->store.runDetails(2,owned.id(),List.of(run.id())));
  fail(400,()->store.runDetails(1,owned.id(),Collections.nCopies(51,run.id())));
 }
 @Test void malformedChoicesRetainAnswerAsTextWithoutAStoredCard(){var s=session(1);store.admit(1,command(s,"malformed-choice","q"));var r=claim(s);var malformed=new ChoiceCard("bad","title",List.of(new ChoiceOption("a","A","A")));store.complete(1,r.id(),r.fence(),"worker-1","COMPLETED","raw answer",List.of(),Map.of(),List.of(malformed));assertTrue(store.choices(1,r.id()).isEmpty());assertEquals("raw answer",store.get(1,r.id()).checkpoint());}
 @Test void deleteRacingCompletionNeverRevivesContent()throws Exception{var s=session(1);store.admit(1,command(s,"racing-delete","q"));var r=claim(s);var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);try{var a=pool.submit(()->{start.await();base.deleteSession(1,s.id());return true;});var b=pool.submit(()->{start.await();try{finish(r,"COMPLETED","late");return true;}catch(AssistantFailure e){assertEquals(404,e.status());return false;}});start.countDown();a.get(5,TimeUnit.SECONDS);b.get(5,TimeUnit.SECONDS);assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_messages WHERE body<>''",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_run_events",Integer.class));}finally{pool.shutdownNow();}}
 @Test void replayLookupCannotQueueOrChangeTheOriginalExecution(){var s=session(1);var c=command(s,"read-replay-key","question");assertTrue(store.replayAdmission(1,c).isEmpty());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));var accepted=store.admit(1,c);assertEquals(accepted.run().id(),store.replayAdmission(1,c).orElseThrow().run().id());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));}
 @Test void standaloneRetrievalHasItsOwnIdentityAndDoesNotCreateAChat(){var s=session(1);var c=command(s,"retrieval-only-key","山水");var accepted=store.retrieval(1,c);assertEquals("RETRIEVAL",accepted.run().kind());assertEquals("_retrieval",accepted.run().modelId());assertEquals(accepted.run().id(),store.retrieval(1,c).run().id());var run=claim(s);store.markIntent(1,run.id(),run.fence(),"worker-1","RETRIEVAL");store.complete(1,run.id(),run.fence(),"worker-1","COMPLETED","",List.of(),Map.of(),List.of());assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_runs WHERE kind='CHAT'",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM assistant_messages WHERE role='ASSISTANT'",Integer.class));}
 @Test void automaticSummaryRequiresOptInIdleCompletedHeadAndNoBusyTurn(){var s=session(1);completed(s,"auto-first-chat");clock.value=clock.value.plusSeconds(31);assertTrue(store.automaticSummaryCandidates(1,Duration.ofSeconds(30),10).isEmpty());var current=base.session(1,s.id());base.updateSession(1,s.id(),current.version(),null,null,true);var candidates=store.automaticSummaryCandidates(1,Duration.ofSeconds(30),10);assertEquals(1,candidates.size());assertEquals("mock-text",candidates.get(0).modelId());store.admit(1,command(s,"auto-busy-chat","next"));assertTrue(store.automaticSummaryCandidates(1,Duration.ofSeconds(30),10).isEmpty());}
 @Test void pendingCapacityIsBoundedAcrossSessionsAndOwners(){
  var bounded=new AssistantExecutionStore(jdbc.getDataSource(),base,clock,Duration.ofHours(1),4,4,2,1,3,2);
  var a=session(1);var b=session(1);var c=session(1);var d=session(2);var e=session(2);
  bounded.admit(1,command(a,"pending-first","a"));bounded.admit(1,command(b,"pending-second","b"));fail(429,()->bounded.admit(1,command(c,"pending-owner-limit","c")));
  bounded.admit(2,new Admission(d.id(),d.activeBranchId(),0,"pending-third","d",List.of(),"mock-text",Map.of()));fail(429,()->bounded.admit(2,new Admission(e.id(),e.activeBranchId(),0,"pending-global-limit","e",List.of(),"mock-text",Map.of())));
  assertEquals(3,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));assertEquals(3,jdbc.queryForObject("SELECT count(*) FROM assistant_messages",Integer.class));
 }
 @Test void retrievalIntentAlsoBecomesUncertainWithoutAutomaticReplay(){var s=session(1);store.retrieval(1,command(s,"uncertain-rag","reference"));var r=claim(s);store.markIntent(1,r.id(),r.fence(),"worker-1","RETRIEVAL");clock.value=clock.value.plusSeconds(11);store.recoverExpired(10);var finalRun=store.get(1,r.id());assertTrue(finalRun.executionUncertain());assertEquals("DISPATCH_RESULT_UNCERTAIN",finalRun.lastError());assertTrue(store.pendingSessions(10).isEmpty());}
 @Test void illustratedReplyKeepsItsInputAndAttachmentOrder() {
  var s = session(1);
  var first = UUID.fromString("00000000-0000-4000-8000-000000000002");
  var second = UUID.fromString("00000000-0000-4000-8000-000000000001");
  for (var image : List.of(second, first)) {
   base.reserveAttachment(1, s.id(), "illustration-" + image, "a".repeat(64), image,
       image.toString(), "fixture.png", "image/png", 8, "b".repeat(64), 1, 1);
   base.readyAttachment(1, image, 1, 1);
  }
  var ordered = List.of(first, second);
  var run = store.admit(1, new Admission(s.id(), s.activeBranchId(), 0, "illustrated-reply",
      "分析意象", ordered, "mock-vision", Map.of())).run();
  var input = store.context(1, run.id(), 32).get(0);
  assertEquals(run.inputMessageId(), input.id());
  assertEquals(ordered, input.attachmentIds());

  var answer = "### 古树\n![古树](assistant-crop:2,bbox_2d,100,200,600,700)\n枝干向上伸展。";
  finish(claim(s), "COMPLETED", answer);
  var history = base.history(1, s.id(), null, false, 100);
  assertEquals(2, history.size());
  assertEquals(ordered, history.get(0).attachmentIds());
  assertEquals(input.id(), history.get(1).parentMessageId());
  assertEquals(answer, history.get(1).body());
 }

 @Test void editedImageReplayUsesImmutableForkAfterHeadMovesAndDeletion(){
  var s=session(1);UUID image=UUID.randomUUID();base.reserveAttachment(1,s.id(),"edited-image-upload","a".repeat(64),image,image.toString(),"fixture.png","image/png",8,"b".repeat(64),1,1);base.readyAttachment(1,image,1,1);
  var first=store.admit(1,new Admission(s.id(),s.activeBranchId(),0,"edited-image-first","original",List.of(image),"mock-vision",Map.of())).run();var running=claim(s);finish(running,"COMPLETED","original answer");var branch=base.branches(1,s.id()).get(0);var revised=base.reviseMessage(1,s.id(),branch.id(),first.inputMessageId(),branch.version(),"edited-image-revise","revised image question");
  var persisted=new Admission(s.id(),revised.id(),revised.version(),"edited-image-run","revised image question",List.of(image),"mock-vision",Map.of());var browser=new Admission(s.id(),revised.id(),revised.version(),"edited-image-run","revised image question",List.of(),"mock-vision",Map.of());assertTrue(store.replayEditedInput(1,browser).isEmpty());var accepted=store.admitEdited(1,persisted).run();assertEquals(accepted.id(),store.replayEditedInput(1,browser).orElseThrow().run().id());var active=claim(s);finish(active,"COMPLETED","edited answer");assertEquals(accepted.id(),store.replayEditedInput(1,browser).orElseThrow().run().id());fail(404,()->store.ownedSessionForRequest(2,accepted.id()));base.deleteSession(1,s.id());jdbc.update("DELETE FROM assistant_message_attachments WHERE session_id=?",s.id());assertEquals(s.id(),store.ownedSessionForRequest(1,accepted.id()));fail(410,()->store.replayEditedInput(1,browser));fail(409,()->store.replayEditedInput(1,new Admission(s.id(),revised.id(),revised.version(),"edited-image-run","changed payload",List.of(),"mock-vision",Map.of())));
 }
 @Test void concurrentClaimersShareTheDatabaseGlobalExecutingLimit()throws Exception{
  var limited=new AssistantExecutionStore(jdbc.getDataSource(),base,clock,Duration.ofHours(1),4,4,1,1);var first=session(1);var second=session(2);limited.admit(1,command(first,"concurrent-slot-a","a"));limited.admit(2,new Admission(second.id(),second.activeBranchId(),0,"concurrent-slot-b","b",List.of(),"mock-text",Map.of()));var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
  try{var a=pool.submit(()->{start.await();return limited.claim(1,first.id(),"concurrent-worker-a",Duration.ofSeconds(10));});var b=pool.submit(()->{start.await();return limited.claim(2,second.id(),"concurrent-worker-b",Duration.ofSeconds(10));});start.countDown();var left=a.get(5,TimeUnit.SECONDS);var right=b.get(5,TimeUnit.SECONDS);assertEquals(1,(left.isPresent()?1:0)+(right.isPresent()?1:0));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs WHERE status='EXECUTING'",Integer.class));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs WHERE status='QUEUED'",Integer.class));}finally{pool.shutdownNow();}
 }
 @Test void concurrentIdenticalAdmissionsPersistOneUserAndOneRun()throws Exception{
  var s=session(1);var command=command(s,"concurrent-identical-chat","question");var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
  try{var a=pool.submit(()->{start.await();return store.admit(1,command);});var b=pool.submit(()->{start.await();return store.admit(1,command);});start.countDown();var left=a.get(5,TimeUnit.SECONDS);var right=b.get(5,TimeUnit.SECONDS);assertEquals(left.run().id(),right.run().id());assertNotEquals(left.replay(),right.replay());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_messages WHERE role='USER'",Integer.class));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_runs",Integer.class));assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM assistant_requests WHERE operation='CHAT_EXECUTION'",Integer.class));}finally{pool.shutdownNow();}
 }
}
