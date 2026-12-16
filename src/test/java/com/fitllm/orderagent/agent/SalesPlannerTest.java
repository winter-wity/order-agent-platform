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
