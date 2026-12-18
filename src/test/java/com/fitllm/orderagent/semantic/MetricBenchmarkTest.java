package com.fitllm.orderagent.semantic;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MetricBenchmarkTest {
    @Test void missingAliasAndFailedModelLeaveLexicalLookupAvailable() throws Exception {
        var registry = new MetricDefinitionRegistry() {
            @Override public List<MetricDefinition> getAll() {
                var result = new ArrayList<>(super.getAll());
                result.add(new MetricDefinition("NEW","新增指标","t","count(*)","无","说明"));
                return result;
            }
        };
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var search = new MetricSearch(registry, text -> {
            calls.incrementAndGet();
            throw new NoClassDefFoundError("simulated model failure");
        });
        try {
            assertEquals("STOCK",search.find("库存怎么算").get(0).code());
            assertEquals("ORDER_COUNT_GMV",search.find("客单价怎么算").get(0).code());
            assertEquals(1, calls.get());
        } finally {search.close();}
    }

    @Test void compareRetrieval() throws Exception {
        var search=new MetricSearch(new MetricDefinitionRegistry());
        try {
            var lines=new ClassPathResource("eval/metric-50.psv").getContentAsString(StandardCharsets.UTF_8);
            var rows=new ArrayList<String>();
            int base=0,hybrid=0;
            assertEquals(9,search.semanticScores("发货").size());
            for(String line:lines.lines().toList()) {
                var c=line.split("\\|");
                for(int i=1;i<c.length;i++) {
                    String q=c[i]+"怎么算";
                    String b=search.find(q,false).stream().findFirst().map(MetricSearch.Card::code).orElse("NONE");
                    String h=search.find(q,true).stream().findFirst().map(MetricSearch.Card::code).orElse("NONE");
                    if(c[0].equals(b)) base++;
                    if(c[0].equals(h)) hybrid++;
                    rows.add(q+"|"+c[0]+"|"+b+"|"+h);
                }
            }
            Files.write(Path.of("target/metric-results.psv"),rows);
            Files.writeString(Path.of("target/metric-score.txt"),"lexical="+base+"/50 hybrid="+hybrid+"/50");
            assertEquals(50,rows.size());
            assertTrue(hybrid>=base);
            assertTrue(search.find("商品销售额毛利率怎么算").isEmpty());
            assertTrue(search.find("用户购买金额排行怎么算").stream().noneMatch(c->c.code().equals("TOP_PRODUCTS")));
            assertTrue(search.find("销量变动影响怎么算").stream().noneMatch(c->c.code().equals("CATEGORY_SALES")));
            assertTrue(rows.stream().filter(r->r.contains("|NONE|NONE|")).allMatch(r->r.endsWith("|NONE")));
        } finally {search.close();}
    }
}
