package com.getjobs.application.service;
import com.getjobs.application.controller.AiWorkbenchController;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
public class AiWorkbenchPreviewTest {
 @Test void mismatchIsSuccessfulRequestNotConnectionFailureAndNeverNeedsBoss() throws Exception {
  HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); AtomicInteger calls=new AtomicInteger();
  server.createContext("/v1/chat/completions",x->{calls.incrementAndGet();byte[] b="{\"choices\":[{\"message\":{\"content\":\"{\\\"match\\\":false,\\\"reason\\\":\\\"样本不匹配\\\"}\"}}]}".getBytes(StandardCharsets.UTF_8);x.sendResponseHeaders(200,b.length);x.getResponseBody().write(b);x.close();});
  server.start();
  try { Map<String,String> f=new HashMap<>();f.put("baseUrl","http://127.0.0.1:"+server.getAddress().getPort());f.put("apiKey","fictional-preview-key");f.put("model","chosen-model");f.put("channel","fallback");f.put("consent","true");f.put("keyConfirmed","true");f.put("resume","虚构简历样本：开发演示系统");f.put("jd","虚构岗位样本：完全不同方向");
   Map<String,Object> result=new AiWorkbenchController().run("preview",f);
   assertEquals(true,result.get("requestOk"),result.toString()); assertEquals(false,result.get("qualityOk")); assertEquals("备用",result.get("channel")); assertEquals(1,calls.get());
  } finally {server.stop(0);}
 }
 @Test void consentIsRequiredAndNoBackendOrBossIsNeeded() {
  Map<String,String> f=new HashMap<>();f.put("apiKey","fictional-key");f.put("keyConfirmed","true");
  Map<String,Object> result=new AiWorkbenchController().run("preview",f);
  assertEquals(false,result.get("requestOk"));assertEquals("INVALID_CONFIG",result.get("category"));
 }
 @Test void authenticationFailureRemainsRequestFailureWithoutFallback() throws Exception {
  HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);AtomicInteger calls=new AtomicInteger();
  server.createContext("/v1/chat/completions",x->{calls.incrementAndGet();byte[] bytes="{}".getBytes(StandardCharsets.UTF_8);x.sendResponseHeaders(401,bytes.length);x.getResponseBody().write(bytes);x.close();});server.start();
  try {Map<String,String> f=new HashMap<>();f.put("baseUrl","http://127.0.0.1:"+server.getAddress().getPort());f.put("apiKey","fictional-key");f.put("keyConfirmed","true");f.put("consent","true");f.put("model","chosen");f.put("resume","虚构简历");f.put("jd","虚构岗位");
   Map<String,Object> result=new AiWorkbenchController().run("preview",f);assertEquals(false,result.get("requestOk"));assertEquals("AUTH",result.get("category"));assertEquals(1,calls.get());
  }finally{server.stop(0);}
 }
}
