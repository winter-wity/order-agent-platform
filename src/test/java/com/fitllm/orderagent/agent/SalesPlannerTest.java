package com.fitllm.orderagent.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fitllm.orderagent.security.MerchantContextHolder;
import com.fitllm.orderagent.service.ToolCallLogService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"ai.llm.enabled=false","ORDER_AGENT_PLANNER_ENABLED=false"})
class SalesPlannerTest {
    @Autowired ObjectMapper json;
    @Autowired OrderAnalyticsTools tools;
    @Autowired AgentBudgetGuard guard;
    @Autowired ToolCallLogService logs;
    @Autowired ToolChatClient live;

    private ChatBiConversationService service(ToolChatClient client) {
        var agent = new ChatBiAgentService(tools, null, logs, guard, false,"","","",5);
        agent.configureSalesPlanner(client,json,client != null);
        return new ChatBiConversationService(agent,json,10,60000);
    }

    @BeforeEach void setup() { MerchantContextHolder.setContext(1001,"bench"); }
    @AfterEach void clear() { MerchantContextHolder.clear(); }

    private ObjectNode reply(String name, String args) {
        var msg = json.createObjectNode().put("role","assistant");
        msg.putArray("tool_calls").addObject().put("id","call1").put("type","function")
                .putObject("function").put("name",name).put("arguments",args);
        return msg;
    }

    private static final String VALID = "{\"from\":\"2026-10\",\"to\":\"2026-11\",\"excludeDeleted\":true}";

    @Test void thresholdIsStrictAndIndependentOfDisplayedRounding() {
        var plan=SalesPlan.parse("对比10月和11月销售额如果降幅超过20%再分析商品");
        var base=new java.math.BigDecimal("1000");
        for (String delta : List.of("-200.00","-200.01","-199.99")) {
            var amount=new java.math.BigDecimal(delta);
            var change=new ChatBiAgentService.SalesChange(java.time.YearMonth.of(2026,10),
                    java.time.YearMonth.of(2026,11),base,base.add(amount),amount,new java.math.BigDecimal("-20.00"));
            assertEquals(delta.equals("-200.01"),plan.shouldExpand(change));
        }
    }

    @Test void diagnosticUsesObservedDataAndReconcilesAmounts() {
        for (String tool : List.of("quantity_mix","explain_sales")) {
            var r=service((m,d)->{
                assertTrue(m.get(0).path("content").asText().contains("baseQuantity=46"));
                return reply(tool,VALID);
            }).ask("诊断2026年11月销售额环比",null);
            assertTrue(r.isSuccess(),r::getAnswer);
            if (tool.equals("quantity_mix")) {
                var split=assertInstanceOf(SalesAgentExecutor.Split.class,r.getStructuredResult());
                assertEquals(0,split.quantityEffect().add(split.priceMixEffect()).compareTo(new java.math.BigDecimal("-4776")));
                assertEquals(2,r.getToolInvocations().size());
            } else assertEquals(4,r.getToolInvocations().size());
        }
    }

    @Test void zeroVolumeAllowsOnlyOneCorrectionWithoutRepeatingSummaries() {
        String args=VALID.replace("2026-10","2025-12").replace("2026-11","2026-01");
        for(boolean correct:List.of(true,false)) {
            var r=service((m,d)->{
                if(m.size()==2) return reply("quantity_mix",args);
                assertTrue(m.get(3).path("content").asText().contains("零销量"));
                return reply(correct?"explain_sales":"quantity_mix",args);
            }).ask("诊断2026年1月销售额环比",null);
            assertEquals(2,r.getPlanningAttempts().size());
            assertEquals(correct?4:2,r.getToolInvocations().size());
            assertEquals(correct,r.isSuccess(),r::getAnswer);
        }
    }

    @Test void correctsInvalidMonthBeforeReadingData() {
        var service = service((messages,definitions) -> {
            assertEquals(2, definitions.size());
            if (messages.size()==2) return reply("explain_sales",VALID.replace("2026-10","2025-10"));
            assertEquals("call1",messages.get(3).path("tool_call_id").asText());
            return reply("explain_sales",VALID);
        });
        var r = service.ask("2026年11月销售额环比分析",null);
        assertTrue(r.isSuccess());
        assertEquals(2,r.getPlanningAttempts().size());
        assertEquals(4,r.getToolInvocations().size());
        assertEquals("MODEL_SALES_ATTRIBUTION",r.getEngineMode());
    }

    @Test void wrongToolCannotSilentlyReplaceAttribution() {
        var r = service((m,d)->reply("compare_sales",VALID)).ask("2026年11月销售额环比分析",null);
        assertFalse(r.isSuccess());
        assertTrue(r.getToolInvocations().isEmpty());
        var fixed = service((m,d)->reply(m.size()==2?"compare_sales":"explain_sales",VALID))
                .ask("2026年11月销售额环比分析",null);
        assertEquals("MODEL_SALES_ATTRIBUTION",fixed.getEngineMode());
        assertEquals(4,fixed.getToolInvocations().size());
    }

    @Test void noReadAfterRejectedPlans() {
        for(String args : List.of(VALID.replace("true","false"),VALID+"{}", "{}", "null",
                VALID.replace("}",",\"merchantId\":1002}"))) {
            var r = service((m,d)->reply("explain_sales",args)).ask("2026年11月销售额环比分析",null);
            assertFalse(r.isSuccess());
            assertEquals(2,r.getPlanningAttempts().size());
            assertTrue(r.getToolInvocations().isEmpty());
            assertNull(guard.currentContext());
        }
    }

    // 每题最多两轮。最后一题由测试注入一次不适用的工具，单独记录真实模型纠正结果。
    @Test @EnabledIfEnvironmentVariable(named="RUN_DIAG_LIVE",matches="true")
    void diagnosticLive() throws Exception {
        var report=new ArrayList<String>();
        boolean passed=true;
        for(int i=0;i<5;i++){
            boolean inject=i==4;
            var client=service((messages,defs)->inject && messages.size()==2
                    ? reply("quantity_mix",VALID.replace("2026-10","2026-09").replace("2026-11","2026-10"))
                    : live.nextMessage(messages,defs));
            String question=List.of("诊断2026年11月销售额环比","复盘2026年11月和12月销售额",
                    "诊断2026年10月销售额环比","诊断2027年1月销售额环比","诊断2026年10月销售额环比").get(i);
            var r=client.ask(question,null);
            boolean split="MODEL_QUANTITY_MIX".equals(r.getEngineMode());
            var summary=json.valueToTree(r.getStructuredResult());
            boolean ok=r.isSuccess() && (split && i<2 || "MODEL_SALES_ATTRIBUTION".equals(r.getEngineMode()))
                    && r.getToolInvocations().size()==(split?2:4)
                    && summary.at("/change/delta").asDouble(Double.NaN)==new int[]{-4776,15522,9154,-19900,9154}[i]
                    && (!inject || r.getPlanningAttempts().size()==2);
            report.add(json.writeValueAsString(Map.of("question",question,"injected",inject,"ok",ok,
                    "engine",r.getEngineMode(),"plans",r.getPlanningAttempts(),"tokens",r.getTotalTokens(),
                    "elapsedMs",r.getLatencyMs(),"model",System.getenv().getOrDefault("ORDER_AGENT_MODEL",""))));
            Files.write(Path.of("target/diagnosis-live.jsonl"),report);
            passed &= ok;
            if(!ok && r.getPlanningAttempts().isEmpty()) break;
        }
        assertTrue(passed,"查看 target/diagnosis-live.jsonl");
    }

    // 固定十组商户、月份和删除口径，扩展 100 条有预期结果的回归用例。
    @Test void branchMatrix() throws Exception {
        var cases=new ClassPathResource("eval/sales-50.psv").getContentAsString(StandardCharsets.UTF_8)
                .lines().filter(s->s.contains("|请对比")).toList();
        assertEquals(10,cases.size());
        var rows=new ArrayList<String>();
        var failures=new ArrayList<String>();
        var rule=service(null);
        for(String line:cases){
            String[] c=line.split("\\|");
            MerchantContextHolder.setContext(Long.parseLong(c[0]),"matrix");
            long base=Long.parseLong(c[6]),now=Long.parseLong(c[7]);
            String range=c[1].substring(3);
            for(String variant:List.of("0","20","52.17","90","诊断","复盘","分析","100","负数","缺少单位")){
                String q;
                String mode;
                if(List.of("0","20","52.17","90").contains(variant)){
                    q=c[1]+"，如果降幅超过"+variant+"%再分析前2个商品";
                    boolean expand=base>0 && (base-now)*100d>base*Double.parseDouble(variant);
                    mode=expand?"SALES_ATTRIBUTION":"MONTH_COMPARISON";
                } else if(List.of("诊断","复盘","分析").contains(variant)){
                    q=variant+range;
                    mode=variant.equals("分析") || base==0 || now==0?"SALES_ATTRIBUTION":"QUANTITY_MIX";
                } else {
                    q=c[1]+"，若下降超过"+switch(variant){case "100"->"100%";case "负数"->"-1%";default->"20";}+"再分析商品";
                    mode="CLARIFY";
                }
                var r=rule.ask(q,null);
                var payload=json.valueToTree(r);
                var result=payload.path("structuredResult");
                var change=result.has("change")?result.get("change"):result;
                var calls=payload.path("toolInvocations");
                boolean ok=mode.equals("CLARIFY")?"CLARIFY".equals(r.getRouteType()) && calls.size()==0:
                    r.isSuccess() && mode.equals(r.getEngineMode()) && calls.size()==(mode.equals("SALES_ATTRIBUTION")?4:2)
                    && change.path("baseAmount").asDouble(-1)==base && change.path("currentAmount").asDouble(-1)==now
                    && change.path("delta").asDouble(Double.NaN)==now-base;
                rows.add(String.join("|",c[0],q,mode,c[6],c[7],r.getRouteType(),r.getEngineMode(),""+calls.size(),""+ok));
                if(!ok) failures.add(rows.get(rows.size()-1));
            }
        }
        Files.write(Path.of("target/branch-100.psv"),rows);
        assertEquals(100,new HashSet<>(rows).size());
        assertTrue(failures.isEmpty(),()->failures.stream().limit(3).toList().toString());
    }

    @Test void plannerOutageIsVisibleAndOnlyOpenRequestsMayRecover(){
        var offline=service((m,d)->{throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_GATEWAY);});
        var r=offline.ask("诊断2026年11月销售额环比","outage");
        assertEquals("FALLBACK_QUANTITY_MIX",r.getEngineMode());
        var entry=logs.listRecent(10).stream().filter(row->r.getTraceId().equals(row.getTraceId())).findFirst().orElseThrow();
        assertTrue(entry.getErrorMessage().contains("FALLBACK_QUANTITY_MIX:模型服务不可用"));
        assertTrue(r.getAnswer().contains("未提供商品归因"));
        assertEquals(2,r.getAttemptCount());
        assertTrue(r.getSteps().stream().anyMatch(e->e.stage().equals("降级")));
        assertEquals("QUANTITY_MIX",offline.ask("这两个月量价拆解","outage").getEngineMode());
        assertEquals("FALLBACK_MONTH_COMPARISON",offline.ask("诊断2026年10月销售额环比",null).getEngineMode());
        assertFalse(offline.ask("2026年10月销售额环比量价拆解",null).isSuccess());
        var explicit=offline.ask("2026年11月销售额环比分析",null);
        assertFalse(explicit.isSuccess());
        assertEquals(0,explicit.getAttemptCount());
        assertNull(guard.currentContext());
    }

    @Test void httpContractChecksCorrectionAndMetersBothResponses() throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        var bodies=new java.util.concurrent.CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        server.createContext("/chat/completions",exchange->{
            try(exchange) {
                bodies.add(json.readTree(exchange.getRequestBody()));
                var response=json.createObjectNode();
                response.putObject("usage").put("prompt_tokens",20).put("completion_tokens",5);
                response.putArray("choices").addObject().set("message",reply("quantity_mix",
                        bodies.size()==1?VALID.replace("2026-11","2026-12"):VALID));
                var bytes=json.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var http=new OpenAiToolChatClient(org.springframework.web.client.RestClient.builder(),guard,
                    "http://127.0.0.1:"+server.getAddress().getPort()+"/chat/completions","test-only","fixture");
            var result=service(http).ask("诊断2026年11月销售额环比",null);
            assertEquals("MODEL_QUANTITY_MIX",result.getEngineMode(),result::getAnswer);
            assertEquals(2,bodies.size());
            assertEquals(2,bodies.get(0).path("tools").size());
            assertEquals("call1",bodies.get(1).at("/messages/3/tool_call_id").asText());
            assertEquals(2,result.getToolInvocations().size());
            assertEquals(50,result.getTotalTokens());
            assertNull(guard.currentContext());
        } finally { server.stop(0); }
    }

    @Test void ruleBaseline() throws Exception { benchmark(null); }

    @Test @EnabledIfEnvironmentVariable(named="RUN_SALES_LIVE",matches="true")
    void liveComparison() throws Exception {
        for (String env : List.of("ORDER_AGENT_API_KEY","ORDER_AGENT_CHAT_URL","ORDER_AGENT_MODEL")) {
            assertFalse(System.getenv().getOrDefault(env,"").isBlank(), "缺少 " + env);
        }
        benchmark(null);
        benchmark(live);
    }

    private void benchmark(ToolChatClient client) throws Exception {
        var service = service(client);
        var cases = new ClassPathResource("eval/sales-50.psv").getContentAsString(StandardCharsets.UTF_8)
                .lines().skip(1).toList();
        assertEquals(50,cases.size());
        var output = new ArrayList<String>();
        var failures = new ArrayList<String>();
        int selection=0,params=0,completed=0,clarified=0;
        for (String line : cases) {
            var c = line.split("\\|");
            MerchantContextHolder.setContext(Long.parseLong(c[0]),"bench");
            var r = service.ask(c[1],null);
            var node = json.valueToTree(r);
            var calls = node.path("toolInvocations");
            boolean ok;
            if (c[2].equals("CLARIFY")) {
                ok = "CLARIFY".equals(r.getRouteType()) && calls.isEmpty() && r.getPlanningAttempts().isEmpty();
                if(ok) clarified++;
            } else {
                boolean detail = c[2].equals("explain_sales");
                var first = node.path("planningAttempts").path(0);
                String mode = (client==null?"":"MODEL_")+(detail?"SALES_ATTRIBUTION":"MONTH_COMPARISON");
                boolean selected = client==null ? mode.equals(r.getEngineMode()) : first.path("tool").asText().equals(c[2]);
                boolean argsOk = calls.size()==(detail?4:2);
                for(int i=0;i<calls.size();i++) {
                    var call=calls.get(i);
                    var args=json.readTree(call.path("arguments").asText());
                    var month=java.time.YearMonth.parse(c[3+i%2]);
                    argsOk &= call.path("success").asBoolean() && c[5].equals(args.path("excludeDeleted").asText())
                            && (i<2 ? "categorySales".equals(call.path("toolName").asText())
                            && month.atDay(1).toString().equals(args.path("startDate").asText())
                            && month.atEndOfMonth().toString().equals(args.path("endDate").asText())
                            : "monthlyProductSales".equals(call.path("toolName").asText())
                            && month.toString().equals(args.path("month").asText()));
                }
                if(selected) selection++;
                if(selected && (client==null ? argsOk : first.path("validArguments").asBoolean())) params++;
                var data=node.path("structuredResult");
                var change=detail?data.path("change"):data;
                ok=r.isSuccess() && mode.equals(r.getEngineMode()) && argsOk
                        && change.path("baseAmount").asDouble(-1)==Double.parseDouble(c[6])
                        && change.path("currentAmount").asDouble(-1)==Double.parseDouble(c[7])
                        && change.path("delta").asDouble(Double.NaN)==Double.parseDouble(c[7])-Double.parseDouble(c[6])
                        && (!detail || (c[8].equals("0") ? data.path("products").isArray() && data.path("products").isEmpty()
                        : c[8].equals(data.at("/products/0/productId").asText())));
                if(ok) completed++;
            }
            if(!ok) failures.add(c[1]);
            output.add(json.writeValueAsString(Map.of("case",line,"ok",ok,"engine",r.getEngineMode(),
                    "plans",r.getPlanningAttempts(),"tokens",r.getTotalTokens(),"latencyMs",r.getLatencyMs(),
                    "args",Objects.toString(r.getToolArgs(),""))));
        }
        String name=client==null?"rule":"live";
        Files.write(Path.of("target/sales-"+name+".jsonl"),output);
        String score=name+" selection="+selection+"/40 firstCorrectCall="+params+"/40 completed="+completed+"/40 clarify="+clarified+"/10";
        Files.writeString(Path.of("target/sales-"+name+".txt"),score);
        assertTrue(failures.isEmpty(),score+" "+failures);
    }
}
