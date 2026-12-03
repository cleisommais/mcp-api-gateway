package com.prreview.agent.service;

import com.prreview.agent.provider.OllamaModelClient;
import com.prreview.common.json.Json;
import com.prreview.domain.model.*;
import com.prreview.domain.port.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class PhaseOneRegressionTest {
  @Test void investigatorHonorsTheSameConfiguredModelOutputLimit() throws Exception {
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/",e->{
      Object result=switch(e.getRequestURI().getPath()){
        case "/api/version"->Map.of("version","fixture");
        case "/api/show"->Map.of("details",Map.of());
        default->Map.of("models",List.of());};
      var bytes=Json.write(result).getBytes();e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);e.close();
    });server.start();
    try{
      var env=new HashMap<String,String>();env.put("OLLAMA_BASE_URL","http://127.0.0.1:"+server.getAddress().getPort()+"/");
      env.put("REVIEW_MODE","verified");env.put("OLLAMA_MAX_OUTPUT_TOKENS","4096");
      env.put("CLEAN_AUDIT_OUTPUT_TOKENS","4096");env.put("RECOVERY_OUTPUT_TOKENS","4096");env.put("INVESTIGATOR_OUTPUT_TOKENS","8192");
      assertThrows(IllegalArgumentException.class,()->{try(var ignored=new ReviewService(env,"github","owner/repo")) {}});
    }finally{server.stop(0);}
  }

  @Test void incompleteExclusionDiagnosticsCannotAssertRepositoryCompleteness() throws Exception {
    var found=new PinnedTreeMatches("b".repeat(40),List.of("symbol"),List.of(),false,true,1,
        new PinnedTreeMatches.SearchScope(true,0,List.of(),true));
    assertThrows(java.io.IOException.class,()->found.checked("b".repeat(40),List.of("symbol")));
  }
  @Test void legacySearchResponsesCannotClaimRepositoryAbsence() throws Exception {
    var legacy=Map.of("sha","b".repeat(40),"literals",List.of("symbol"),"snippets",List.of(),
        "truncated",false,"complete",true,"filesSearched",1);
    var result=Json.<PinnedTreeMatches>read(Json.write(legacy),new io.modelcontextprotocol.json.TypeRef<>(){});
    result.checked("b".repeat(40),List.of("symbol"));assertFalse(result.complete());
    assertTrue(result.scope().exclusionsTruncated());
  }
  @Test void constructsEveryRoleForAllEightCapturedModels() throws Exception {
    String fixture=new String(getClass().getResourceAsStream("/fixtures/model-capabilities/installed-2026-12-02.json").readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).replace("\ufeff", "");
    var models=Json.<List<Map<String,Object>>>read(fixture,new io.modelcontextprotocol.json.TypeRef<>(){});
    assertEquals(8,models.size());
    for(var model:models){
      var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
      server.createContext("/",e->{
        Object body=switch(e.getRequestURI().getPath()){
          case "/api/version" -> Map.of("version","captured-fixture");
          case "/api/show" -> model;
          case "/api/tags" -> Map.of("models",List.of());
          default -> throw new AssertionError("Construction must never perform inference");
        };
        var bytes=Json.write(body).getBytes();e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);e.close();
      });server.start();
      try{
        var env=new HashMap<String,String>();
        env.put("OLLAMA_BASE_URL","http://127.0.0.1:"+server.getAddress().getPort()+"/");
        env.put("OLLAMA_MODEL",(String)model.get("model"));env.put("VERIFIER_MODEL",(String)model.get("model"));
        env.put("REVIEW_MODE","verified");env.put("REVIEW_DISCOVERY_PASS","context");
        env.put("OLLAMA_THINK","low");env.put("VERIFIER_THINK","low");env.put("CLEAN_AUDIT_THINK","medium");
        try(var session=new ReviewService(env,"github","o/r")){assertNotNull(session);}
      }finally{server.stop(0);}
    }
  }
  @Test void oversizedTextFileIsSkippedWhileSearchClaimsComplete()throws Exception{
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/",e->{
      String path=e.getRequestURI().toString();
      Object body=path.contains("/git/trees/")?Map.of("truncated",false,"tree",List.of(Map.of("path","src/large.ts","type","blob","sha","c".repeat(40),"size",128001))):path.contains("/files?")?List.of(Map.of("filename","A.java","status","modified","patch","@@ -1 +1 @@\n-a\n+b","additions",1,"deletions",1)):Map.of("head",Map.of("sha","b".repeat(40),"repo",Map.of("full_name","o/r")),"base",Map.of("sha","a".repeat(40)),"changed_files",1,"title","title","body","","state","open");
      var bytes=Json.write(body).getBytes();e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);e.close();
    });server.start();
    try{
      var source=new com.prreview.platform.github.client.GitHubChangeSource(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),"o/r",1);
      source.snapshot();var found=source.searchTreeAtCommit("b".repeat(40),List.of("requiredSymbol"));
      assertFalse(found.complete());assertFalse(found.truncated());assertEquals(0,found.filesSearched());assertTrue(found.snippets().isEmpty());
      assertTrue(found.scope().indexedScopeComplete());
      assertEquals(1,found.scope().excludedFileCount());
      assertEquals("file-size-limit",found.scope().excludedFiles().getFirst().reason());
    }finally{server.stop(0);}
  }
  @Test void booleanThinkingModelFailsAtOverviewConstruction() throws Exception {
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/", e -> {
      Object body=switch(e.getRequestURI().getPath()) {
        case "/api/version" -> Map.of("version","fixture");
        case "/api/show" -> Map.of("thinking",Map.of("values",List.of(false,true)),"details",Map.of());
        default -> Map.of("models",List.of());
      };
      var bytes=Json.write(body).getBytes(); e.sendResponseHeaders(200,bytes.length); e.getResponseBody().write(bytes); e.close();
    }); server.start();
    try {
      var env=Map.of("OLLAMA_BASE_URL","http://127.0.0.1:"+server.getAddress().getPort()+"/", "OLLAMA_MODEL","boolean-model", "OLLAMA_THINK","false");
      try(var session=new ReviewService(env,"github","o/r")) { assertNotNull(session); }
    } finally {server.stop(0);}
  }
  @Test void emptyRepairRetryLosesCandidateEvenUnderRecall() throws Exception {
    var finding=Map.of("file","A.java","line",1,"evidence","wrong();","claim","Changed call fails.","severity","HIGH","explanation","The call fails.","claimType","other","claimNature","runtime");
    var calls=new AtomicInteger();
    ReviewModel primary=new ReviewModel(){ public String name(){return "fixture";} public ModelGeneration generate(String s,String i,Map<String,Object> schema)throws Exception {
      return new ModelGeneration(Json.write(Map.of("summary","Review","findings",calls.getAndIncrement()==0?List.of(finding):List.of())),0,0,0);
    }};
    ReviewModel verifier=new ReviewModel(){ public String name(){return "fixture";} public ModelGeneration generate(String s,String i,Map<String,Object> schema){throw new AssertionError("No verifier call expected");}};
    var gate=new CandidateVerifier(primary,verifier,28000); gate.setPublicationGate("recall");
    var snap=new ChangeSnapshot("github","o/r",1,"title","description","a".repeat(40),"b".repeat(40),"o/r","open",1,true,List.of(new FileChange("A.java","modified","@@ -1 +1 @@\n-old();\n+broken();",true,1,1,"code")));
    ChangeSource source=new ChangeSource(){public ChangeSnapshot snapshot(){return snap;} public String fileAtCommit(String sha,String p){return "broken();";} public boolean isCurrent(ChangeSnapshot s){return true;} public void close(){}};
    var report=new ReviewEngine(16384,100,"original",4096).review(source,gate); gate.annotate(report);
    assertEquals("complete",report.get("status")); assertTrue(Json.list(report.get("findings")).isEmpty()); assertEquals(1,Json.list(report.get("unanchoredCandidates")).size());
    var lifecycle=Json.list(report.get("candidateLifecycle"));assertEquals(1,lifecycle.size());
    assertEquals("published-unanchored",Json.map(lifecycle.getFirst()).get("status"));
    assertEquals(Json.map(lifecycle.getFirst()).get("candidateId"),Json.map(Json.list(report.get("unanchoredCandidates")).getFirst()).get("candidateId"));
  }
  @Test void headersThenSlowBodyExceedsRequestTimeout() throws Exception {
    var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
    server.createContext("/api/chat", e->{
      var bytes="{\"done\":true,\"done_reason\":\"stop\",\"message\":{\"content\":\"{}\"}}".getBytes();
      e.sendResponseHeaders(200,bytes.length); e.getResponseBody().flush();
      try{Thread.sleep(900);}catch(InterruptedException ignored){}
      e.getResponseBody().write(bytes);e.close();
    });server.start();
    try {
      var model=new OllamaModelClient(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"),"fixture",8192,Duration.ofMillis(300));
      long started=System.nanoTime(); assertThrows(java.net.http.HttpTimeoutException.class,()->model.generate("policy","data",ReviewEngine.SCHEMA));long elapsed=(System.nanoTime()-started)/1000000;
      assertTrue(elapsed<800);
    }finally{server.stop(0);}
  }
  @Test void plannerCanProduceRequestThatProviderRefusesAt32k()throws Exception{
    String patch="@@ -0,0 +1,3000 @@\n"+"+int variable = 12345;\n".repeat(3000);
    var snap=new ChangeSnapshot("github","o/r",1,"title","description","a".repeat(40),"b".repeat(40),"o/r","open",1,true,List.of(new FileChange("A.java","added",patch,true,3000,0,"code")));
    ChangeSource source=new ChangeSource(){public ChangeSnapshot snapshot(){return snap;}public String fileAtCommit(String sha,String path){return "";}public boolean isCurrent(ChangeSnapshot s){return true;}public void close(){}};
    var actual=new OllamaModelClient(URI.create("http://127.0.0.1:1/"),"fixture",32768,Duration.ofSeconds(1),"low",4096);
    var refused=new AtomicInteger();
    ReviewModel checker=new ReviewModel(){public String name(){return "fixture";}public InputBudget inputBudget(String s,String i,Map<String,Object> schema)throws Exception{return actual.inputBudget(s,i,schema);}public ModelGeneration generate(String s,String i,Map<String,Object> schema)throws Exception{
      var b=actual.inputBudget(s,i,schema);if(!b.fits()){refused.incrementAndGet();throw new java.io.IOException("Actual request over budget: "+b.requestBytes());}
      return new ModelGeneration("{\"summary\":\"Review\",\"findings\":[]}",0,0,0);
    }};
    var report=new ReviewEngine(32768,100,"original",4096).review(source,checker);
    assertEquals(0,refused.get());assertEquals("complete",report.get("status"));
  }
}
