package com.prreview.agent.service;

import com.prreview.common.json.Json;
import com.prreview.domain.model.*;
import com.prreview.domain.port.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RequestRecoveryTest {
    @Test void normalAdmissionDoesNotReserveRecoveryOutputAndRefusesOversizedRecovery() throws Exception {
        var retries = new AtomicInteger();
        ReviewModel first = new ReviewModel() {
            public String name() { return "primary"; }
            public InputBudget inputBudget(String s, String i, Map<String, Object> schema) {
                return new InputBudget(32768, 8192, 1024, 22000);
            }
            public ModelGeneration generate(String s, String i, Map<String, Object> schema) throws Exception {
                throw new IncompleteGeneration("output limit");
            }
        };
        ReviewModel recovery = new ReviewModel() {
            public String name() { return "recovery"; }
            public InputBudget inputBudget(String s, String i, Map<String, Object> schema) {
                return new InputBudget(32768, 12288, 1024, 22000);
            }
            public ModelGeneration generate(String s, String i, Map<String, Object> schema) {
                retries.incrementAndGet();
                return new ModelGeneration("{}", 0, 0, 0);
            }
        };
        var wrapper = new GenerationRecoveryModel(first, recovery);
        assertTrue(wrapper.inputBudget("s", "i", Map.of()).fits());
        assertThrows(ReviewModel.RequestTooLarge.class, () -> wrapper.generate("s", "i", Map.of()));
        assertEquals(0, retries.get());
    }

    @Test void dynamicallyRefusedPatchIsResegmentedWithoutLosingAnyAddedLine() throws Exception {
        var lines = new HashSet<Integer>(); var calls = new AtomicInteger();
        ReviewModel model = new ReviewModel() {
            public String name() { return "dynamic-budget"; }
            public ModelGeneration generate(String system,String input,Map<String,Object> schema) throws Exception {
                calls.incrementAndGet();
                if (input.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1600) throw new RequestTooLarge();
                for (Object value:Json.list(Json.object(input).get("files")))
                    lines.addAll(ReviewEngine.addedLines(Json.text(Json.map(value),"patch")).keySet());
                return new ModelGeneration("{\"summary\":\"Reviewed\",\"findings\":[]}",0,0,0);
            }
        };
        var report=new ReviewEngine(16384,100,"original",4096).review(source(200),model);
        assertEquals("complete",report.get("status")); assertEquals(200,lines.size());
        assertTrue(calls.get()>1 && calls.get()<100); assertTrue(report.get("warnings").toString().contains("resegmented"));
    }

    @Test void impossibleSingleLineRemainsPendingWithoutAnUnboundedLoop() throws Exception {
        var calls=new AtomicInteger();
        ReviewModel model=new ReviewModel(){public String name(){return "refuse";}
            public ModelGeneration generate(String s,String i,Map<String,Object> schema)throws Exception{calls.incrementAndGet();throw new RequestTooLarge();}};
        var report=new ReviewEngine(16384,100,"original",4096).review(source(1),model);
        assertEquals("partial",report.get("status")); assertEquals(1,calls.get());
        assertFalse(Json.list(report.get("errors")).isEmpty());
    }

    @Test void incompleteRecoveryIsBoundedAndReservesItsLargerOutput() throws Exception {
        var firstCalls=new AtomicInteger();var retryCalls=new AtomicInteger();
        ReviewModel first=model(firstCalls,512,true),recovery=model(retryCalls,8192,false);
        var wrapper=new GenerationRecoveryModel(first,recovery);
        assertEquals(512,wrapper.inputBudget("system","input",Map.of()).outputTokens());
        assertEquals(8192,recovery.inputBudget("system","input",Map.of()).outputTokens());
        assertEquals("{}",wrapper.generate("system","input",Map.of()).content());
        assertEquals(1,firstCalls.get());assertEquals(1,retryCalls.get());
        var fails=new GenerationRecoveryModel(first,model(retryCalls,8192,true));
        assertThrows(ReviewModel.IncompleteGeneration.class,()->fails.generate("system","input",Map.of()));
        assertEquals(2,firstCalls.get());assertEquals(2,retryCalls.get());
    }

    private ReviewModel model(AtomicInteger calls,int output,boolean fails){return new ReviewModel(){
        public String name(){return "fixture";}
        public InputBudget inputBudget(String s,String i,Map<String,Object> schema){return new InputBudget(32768,output,1024,1000);}
        public ModelGeneration generate(String s,String i,Map<String,Object> schema)throws Exception{
            calls.incrementAndGet();if(fails)throw new IncompleteGeneration("limit");return new ModelGeneration("{}",0,0,0);}
    };}

    private ChangeSource source(int count){
        String patch="@@ -0,0 +1,"+count+" @@\n"+"+int value = 12345;\n".repeat(count);
        var snapshot=new ChangeSnapshot("github","owner/repo",1,"title","","a".repeat(40),"b".repeat(40),"owner/repo","open",1,true,
                List.of(new FileChange("A.java","added",patch,true,count,0,"code")));
        return new ChangeSource(){public ChangeSnapshot snapshot(){return snapshot;}public String fileAtCommit(String sha,String path){return "";}
            public boolean isCurrent(ChangeSnapshot ignored){return true;}public void close(){}};
    }
}
