package com.fitllm.orderagent.hardening;

import com.fitllm.orderagent.agent.ChatBiConversationService;
import com.fitllm.orderagent.security.MerchantContextHolder;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import java.util.UUID;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"ai.llm.enabled=false","spring.readonly-datasource.url=jdbc:h2:mem:query_review","spring.datasource.url=jdbc:h2:mem:query_review;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE"})
class QueryLogicRegressionTest {
    @Autowired ChatBiConversationService service;
    @BeforeEach void login() { MerchantContextHolder.setContext(1001L,"review"); }
    @AfterEach void logout() { MerchantContextHolder.clear(); }

    @Test void conditionalDrillDownUsesOnlyScopedHistory() {
        String id=UUID.randomUUID().toString();
        String follow="如果降幅超过20%再分析前3个商品";
        assertEquals("CLARIFY",service.ask(follow,id).getRouteType());
        var stop=service.ask("对比2026年10月和11月销售额，如果降幅超过80%再分析前3个商品",id);
        assertTrue(stop.isSuccess(),stop::getAnswer);
        assertEquals(2,stop.getToolInvocations().size());
        var expand=service.ask(follow,id);
        assertTrue(expand.isSuccess(),expand::getAnswer);
        assertEquals(4,expand.getToolInvocations().size());
        assertTrue(expand.getTableRows().size()<=3);
        MerchantContextHolder.setContext(1002L,"review");
        assertEquals("CLARIFY",service.ask(follow,id).getRouteType());
        var zero=service.ask("2026年1月销售额环比，如果降幅超过20%再分析商品",null);
        assertTrue(zero.getAnswer().contains("基期金额为零"),zero::getAnswer);
    }

    @Test void preservesRankingAndRejectsUnsupportedFilters() {
        var member=service.ask("11月会员消费排名前2名",null);
        assertTrue(member.isSuccess(),member::getAnswer);
        assertEquals(2,member.getTableRows().size());
        assertTrue(member.getExecutedSql().toLowerCase().contains("total_spent"));
        for(String q:java.util.List.of("11月不要待发货的订单有多少","11月按会员消费排名包含已删除订单","11月仅已删除订单有多少"))
            assertEquals("CLARIFY",service.ask(q,null).getRouteType(),q);
        MerchantContextHolder.setContext(1002L,"review");
        var stock=service.ask("库存最高的前2个商品",null);
        assertTrue(stock.isSuccess(),stock::getAnswer);
        assertEquals(2,stock.getTableRows().size());
        assertTrue(stock.getTableRows().get(0).containsValue(90),stock.getTableRows()::toString);
    }

    @Test void dataRequestsWithDefinitionWordsStillReadTheRequestedMonth() {
        assertEquals("KNOWLEDGE",service.ask("同时解释一下客单价和GMV的定义",null).getRouteType());
        for (String question : java.util.List.of("按默认口径查2026年11月销售额","2026年11月客单价怎么算出来是多少？",
                "2026年11月各品类销售额按默认口径汇总")) {
            var reply = service.ask(question, "definition");
            assertEquals("TOOL", reply.getRouteType(),reply::getAnswer);
            assertTrue(reply.getToolArgs().contains("2026-11-01"), reply::getToolArgs);
            assertTrue(reply.getToolArgs().contains("2026-11-30"));
            assertTrue(reply.getAnswer().contains(question.contains("客单价") ? "均单金额" : "4378.00"));
        }
        assertEquals("KNOWLEDGE", service.ask("只读查询是什么意思", null).getRouteType());
        assertEquals("CLARIFY", service.ask("查2026年11月销售额并解释口径", null).getRouteType());
    }

    @Test void definitionLookupDoesNotPerformDataQueries() {
        var r=service.ask("客单价怎么算",null);
        assertEquals("KNOWLEDGE",r.getRouteType());
        assertTrue(r.getAnswer().contains("SUM(pay_amount)"));
        assertEquals(0,r.getAttemptCount());
        assertEquals("CLARIFY",service.ask("复购率怎么算",null).getRouteType());
    }

    static Stream<Arguments> questions() {
        return Stream.of("11月","2026 年 11 月","11月1日至30日","11月1日至11月30日","2026-11-01 至 2026-11-30")
                .flatMap(date -> Stream.of(
                    Arguments.of(date+"待发货订单有多少，不含已删除","3 笔","877.00"),
                    Arguments.of(date+"尚未发货订单笔数和应付金额","3 笔","877.00"),
                    Arguments.of(date+"待发货订单不包含已删除订单","3 笔","877.00"),
                    Arguments.of(date+"待发货订单排除已删除","3 笔","877.00"),
                    Arguments.of(date+"待发货订单包含已删除订单","4 笔","1027.00"),
                    Arguments.of(date+"待发货订单算上已删除","4 笔","1027.00"),
                    Arguments.of(date+"各品类销售额","22 件","4378.00"),
                    Arguments.of(date+"销售额包含已删除订单","122 件","24278.00"),
                    Arguments.of(date+"各品类销售额含已删除订单","122 件","24278.00"),
                    Arguments.of(date+"按会员消费排名","NL2SQL","5"),
                    Arguments.of(date+"订单按状态分布","NL2SQL","3")));
    }

    @ParameterizedTest @MethodSource("questions")
    void preservesFilters(String question,String expected,String value) {
        var r=service.ask(question,UUID.randomUUID().toString());
        assertTrue(r.isSuccess(),r::getAnswer);
        if ("NL2SQL".equals(expected)) {
            assertEquals(expected,r.getRouteType());
            assertEquals(Integer.parseInt(value),r.getTableRows().size());
            assertTrue(r.getExecutedSql().contains("2026-11-01") && r.getExecutedSql().contains("2026-12-01"));
            assertEquals(5,r.getTableRows().stream().flatMap(row -> row.entrySet().stream())
                    .filter(e -> "order_cnt".equalsIgnoreCase(e.getKey()))
                    .mapToInt(e -> ((Number)e.getValue()).intValue()).sum());
        } else {
            assertEquals("TOOL",r.getRouteType());
            assertTrue(r.getAnswer().contains(expected) && r.getAnswer().contains(value),r::getAnswer);
            assertTrue(r.getToolArgs().contains("2026-11-01") && r.getToolArgs().contains("2026-11-30"));
        }
    }

    @ParameterizedTest @ValueSource(strings={"今天有多少订单","13月订单有多少","11月待发货和已发货订单有多少",
            "11月已完成订单各品类销售额","11月商品列表","11月每天销售额趋势","2026年2月29日订单数",
            "2026-11-01和2026-11-30订单数","11月30日至1日订单数","11月库存","11月订单排除已发货","11月待发货订单含已删除又排除已删除"})
    void unsupportedFiltersAreNeverSilentlyDropped(String question) {
        for (String id : new String[]{null,UUID.randomUUID().toString()}) {
            var reply=service.ask(question,id);
            assertEquals("CLARIFY",reply.getRouteType(),reply::getAnswer);
            assertTrue(reply.getToolInvocations()==null || reply.getToolInvocations().isEmpty());
        }
    }
}
