package com.auralink.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.auralink.assistant.AssistantWebSearchProperties.Provider;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class AssistantWebSearchClientTest {
 private HttpServer server;
 @AfterEach void close(){if(server!=null)server.stop(0);}
 private URI endpoint()throws Exception{server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.start();return URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/search");}

 @Test void sendsBoundedChineseSearchAndKeepsOnlySafePublicResults()throws Exception{
  URI endpoint=endpoint();AtomicReference<String> query=new AtomicReference<>(),token=new AtomicReference<>();
  server.createContext("/search",exchange->{query.set(exchange.getRequestURI().getRawQuery());token.set(exchange.getRequestHeaders().getFirst("X-Subscription-Token"));byte[] body="""
   {"web":{"results":[
    {"title":"故宫博物院","url":"https://www.dpm.org.cn/","description":"清明上河图公开资料","age":"2 days ago"},
    {"title":"内网","url":"http://127.0.0.1/private","description":"不得显示"},
    {"title":"无摘要","url":"https://example.org/","description":""}
   ]}}
   """.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);try(var out=exchange.getResponseBody()){out.write(body);}});
  try(var client=new AssistantWebSearchClient(endpoint,"test-only-token-123456",8,Duration.ofSeconds(2),new ObjectMapper())){
   var results=client.search("清明上河图 研究");assertEquals(1,results.size());assertEquals("故宫博物院",results.get(0).title());assertTrue(query.get().contains("count=8"));assertTrue(query.get().contains("search_lang=zh-hans"));assertEquals("test-only-token-123456",token.get());
  }
 }

 @Test void mapsAuthorizationAndTimeoutWithoutRetry()throws Exception{
  URI endpoint=endpoint();var calls=new java.util.concurrent.atomic.AtomicInteger();server.createContext("/search",exchange->{calls.incrementAndGet();exchange.sendResponseHeaders(403,-1);exchange.close();});
  try(var client=new AssistantWebSearchClient(endpoint,"test-only-token-123456",3,Duration.ofSeconds(1),new ObjectMapper())){var failure=assertThrows(AssistantWebSearchClient.Failure.class,()->client.search("test"));assertEquals("FORBIDDEN",failure.state());assertEquals(1,calls.get());}
 }

 @Test void tavilyPostsBearerAuthenticatedSearchAndReadsPublicSnippets()throws Exception{
  URI endpoint=endpoint();
  var json=new ObjectMapper();
  var request=new AtomicReference<JsonNode>();
  var method=new AtomicReference<String>();
  var authorization=new AtomicReference<String>();
  server.createContext("/search",exchange->{
   method.set(exchange.getRequestMethod());
   authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
   request.set(json.readTree(exchange.getRequestBody()));
   byte[] body="""
    {"results":[
     {"title":"内网","url":"http://127.0.0.1/private","content":"不可引用"},
     {"title":"故宫博物院","url":"https://www.dpm.org.cn/","content":"清明上河图公开资料"},
     {"title":"第二条","url":"https://example.org/","content":"超过结果上限"}
    ]}
    """.getBytes(StandardCharsets.UTF_8);
   exchange.sendResponseHeaders(200,body.length);
   try(var out=exchange.getResponseBody()){out.write(body);}
  });
  try(var client=new AssistantWebSearchClient(endpoint,"test-only-token-123456",1,Duration.ofSeconds(2),json,Provider.TAVILY)){
   assertEquals(java.util.List.of(new AssistantWebSearchClient.Result(
     "故宫博物院","https://www.dpm.org.cn/","清明上河图公开资料","")),client.search("清明上河图 研究"));
   assertEquals("POST",method.get());
   assertEquals("Bearer test-only-token-123456",authorization.get());
   assertEquals("清明上河图 研究",request.get().get("query").asText());
   assertEquals(1,request.get().get("max_results").asInt());
   assertEquals("basic",request.get().get("search_depth").asText());
   assertFalse(request.get().has("api_key"));
   assertEquals("TAVILY_SEARCH",client.citationProvider());
  }
 }

 @Test void rejectsCredentialAndPrivateCitationLinks(){
  for(String value:new String[]{"http://localhost/x","http://10.0.0.1/x","http://172.16.0.1/x","http://192.168.1.1/x","https://user:pass@example.org/x","javascript:alert(1)"})assertFalse(AssistantWebSearchClient.safePublicUrl(value),value);
  assertTrue(AssistantWebSearchClient.safePublicUrl("https://www.dpm.org.cn/explore"));
 }
}
