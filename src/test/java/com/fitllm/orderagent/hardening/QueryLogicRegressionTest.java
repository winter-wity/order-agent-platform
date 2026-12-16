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

@SpringBootTest(properties={"ai.llm.enabled=false","spring.datasource.url=jdbc:h2:mem:query_review;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE"})
class QueryLogicRegressionTest {
    @Autowired ChatBiConversationService service;
    @BeforeEach void login() { MerchantContextHolder.setContext(1001L,"review"); }
    @AfterEach void logout() { MerchantContextHolder.clear(); }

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
