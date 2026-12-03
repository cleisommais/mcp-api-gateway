package com.prreview.common.json;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoundedHttpTest {
    @Test void dripFeedCannotResetTheDeadlineAndOverflowDoesNotPoisonTheNextCall() throws Exception {
        var executor=Executors.newCachedThreadPool();var calls=new AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(executor);
        server.createContext("/",e->{
            int call=calls.getAndIncrement();e.sendResponseHeaders(200,0);
            try {
                if(call==0)for(int i=0;i<30;i++){e.getResponseBody().write('x');e.getResponseBody().flush();Thread.sleep(40);}
                else e.getResponseBody().write((call==1?"x".repeat(2000):"ok").getBytes());
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}finally{e.close();}
        });server.start();
        try(var client=HttpClient.newHttpClient()){
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/")).build();
            assertThrows(HttpTimeoutException.class,()->BoundedHttp.send(client,request,Duration.ofMillis(300),10000));
            assertThrows(java.io.IOException.class,()->BoundedHttp.send(client,request,Duration.ofSeconds(2),100));
            assertEquals("ok",new String(BoundedHttp.send(client,request,Duration.ofSeconds(2),100).body()));
        }finally{server.stop(0);executor.shutdownNow();}
    }

    @Test void interruptCancelsTheExchangeWithoutLeavingABlockedCaller() throws Exception {
        var serverThreads=Executors.newCachedThreadPool();var caller=Executors.newSingleThreadExecutor();
        var headers=new CountDownLatch(1);var release=new CountDownLatch(1);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(serverThreads);
        server.createContext("/",e->{e.sendResponseHeaders(200,10);e.getResponseBody().flush();headers.countDown();
            try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}finally{e.close();}});
        server.start();var client=HttpClient.newHttpClient();
        try{
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/")).build();
            var done=new CountDownLatch(1);
            var future=caller.submit(()->{try{BoundedHttp.send(client,request,Duration.ofSeconds(30),100);}
                catch(Exception expected){}finally{done.countDown();}});
            assertTrue(headers.await(2,TimeUnit.SECONDS));future.cancel(true);
            assertTrue(done.await(2,TimeUnit.SECONDS));caller.shutdown();assertTrue(caller.awaitTermination(2,TimeUnit.SECONDS));
        }finally{release.countDown();server.stop(0);serverThreads.shutdownNow();caller.shutdownNow();client.close();}
    }
}
