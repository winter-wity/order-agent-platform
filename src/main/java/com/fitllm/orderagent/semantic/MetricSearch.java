package com.fitllm.orderagent.semantic;

import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.springframework.stereotype.Component;
import java.io.*;
import java.util.*;
import java.util.stream.Collectors;

/** 小规模只读指标目录，Lucene BM25 与本地中文 BGE 各自排名后融合。 */
@Component
public final class MetricSearch {
    public record Card(String code,String title,String description,String aliases) {}
    private final List<Card> cards=new ArrayList<>();
    private final ByteBuffersDirectory directory=new ByteBuffersDirectory();
    private final DirectoryReader reader;
    private final IndexSearcher searcher;
    private final java.util.function.Function<String, float[]> encoder;
    private final Map<String,float[]> vectors = new java.util.concurrent.ConcurrentHashMap<>();
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(MetricSearch.class);
    @org.springframework.beans.factory.annotation.Value("${agent.embedding.enabled:true}")
    private boolean enabled=true;
    private final java.util.concurrent.atomic.AtomicBoolean embeddingFailed =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static class Local {
        static final dev.langchain4j.model.embedding.EmbeddingModel MODEL =
                new dev.langchain4j.model.embedding.onnx.bgesmallzhv15q.BgeSmallZhV15QuantizedEmbeddingModel();
    }
    private static float[] encode(String text) {
        return Local.MODEL.embed(text).content().vector();
    }
    private static double cosine(float[] a,float[] b) {
        double dot=0,aa=0,bb=0;
        for(int i=0;i<a.length;i++) {
            dot+=a[i]*b[i];
            aa+=a[i]*a[i];
            bb+=b[i]*b[i];
        }
        return aa*bb==0?0:dot/Math.sqrt(aa*bb);
    }

    Map<String,Double> semanticScores(String query) {
        var result=new HashMap<String,Double>();
        var q=encoder.apply(query);
        for(var c:cards) {
            var vector=vectors.computeIfAbsent(c.code(),k->encoder.apply(c.title()+" "+intent(k)+" "+c.aliases()));
            result.put(c.code(),cosine(q,vector));
        }
        return result;
    }

    private static String intent(String code) {
        return switch(code) {
            case "ORDER_COUNT_GMV" -> "每单平均支付金额和交易总笔数";
            case "MEMBER_SPEND" -> "按买家合计支付金额给客户排序";
            case "TOP_PRODUCTS" -> "按售出件数给商品排序";
            case "CATEGORY_SALES" -> "分类汇总商品销售收入";
            case "FREE_NL2SQL" -> "用自然语言访问数据库的表和权限限制";
            default -> "";
        };
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MetricSearch(MetricDefinitionRegistry registry) throws IOException {
        this(registry, MetricSearch::encode);
    }

    MetricSearch(MetricDefinitionRegistry registry, java.util.function.Function<String, float[]> encoder) throws IOException {
        this.encoder = encoder;
        var aliases=Map.of(
            "ORDER_COUNT_GMV","订单量 订单数 订单笔数 GMV 应付 实付 pay_amount 客单价 均单金额",
            "DAILY_ORDER_TREND","订单趋势 每日 走势 逐日 折线 按天",
            "TOP_PRODUCTS","热销 畅销 商品排行 卖得最好 销量排行",
            "CATEGORY_SALES","品类 类目 估算销售额 销售额 销量 商品贡献 product_price",
            "FREE_NL2SQL","只读查询 SQL 白名单");
        for(var d:registry.getAll()) cards.add(new Card(d.getCode(),d.getName(),
                d.getSourceTables()+"。"+d.getFormula()+"。"+d.getDefaultFilters(),aliases.getOrDefault(d.getCode(), "")));
        cards.add(new Card("STOCK","当前库存","pms_product.stock 表示当前可用件数，没有历史库存快照。","库存 余量 库存量 stock 剩余商品"));
        cards.add(new Card("MEMBER_SPEND","会员消费","按 oms_order.member_username 分组汇总 pay_amount，默认排除删除记录。","会员消费 消费排名 会员排行 member_username"));
        cards.add(new Card("QUANTITY_MIX","量价拆解","销量影响按基期平均单价乘以件数变化计算，其余为平均单价及结构变化。任一月份无销量时改查商品贡献。","量价 均价 平均单价 结构影响 销量影响"));
        cards.add(new Card("FULFILLMENT","发货状态","oms_order.status 为 1 表示待发货；待付款为 0，已发货为 2。","待发货 发货状态 还没发出去 尚未发货 发货队列"));
        try(var analyzer=new StandardAnalyzer(); var writer=new IndexWriter(directory,new IndexWriterConfig(analyzer))){
            for(var c:cards) {
                var doc=new Document();
                doc.add(new TextField("body",c.title()+" "+c.aliases()+" "+c.description(),Field.Store.NO));
                doc.add(new StoredField("code",c.code()));
                writer.addDocument(doc);
            }
        }
        reader=DirectoryReader.open(directory);
        searcher=new IndexSearcher(reader);
        searcher.setSimilarity(new BM25Similarity());
    }

    private int strength(Card c,String query) {
        int best=0;
        for (String term : c.aliases().split(" ")) {
            if (!term.isBlank() && query.contains(term.toLowerCase(Locale.ROOT))) best=Math.max(best,term.length());
        }
        return best;
    }

    public List<Card> find(String text) {
        return find(text,enabled);
    }

    // 口径的对象比“排行”“销量”等通用词优先。线索冲突时不让相似度决定业务含义。
    private boolean compatible(Card c,String q) {
        if (q.matches(".*(?:会员|买家|顾客|用户|客户).*(?:消费|金额|花费|支出).*"))
            return c.code().equals("MEMBER_SPEND");
        if (q.matches(".*(?:销量|数量|单价).*(?:影响|分解|拆解).*"))
            return c.code().equals("QUANTITY_MIX");
        if (q.matches(".*(?:毛利率|净利润|复购率|转化率|退货率|退款率).*")) return false;
        return true;
    }

    List<Card> find(String text,boolean hybrid) {
        String q=text.toLowerCase(Locale.ROOT).replaceAll("\\s+|如何计算|怎么算|怎么计算|口径|是什么意思|定义|含义|[?？]","");
        if(q.isEmpty() || q.length()>256) return List.of();
        var terms=new LinkedHashSet<String>();
        var weights=new LinkedHashMap<String,Integer>();
        for(var c:cards) {
            int w=strength(c,q);
            if(w>0) weights.put(c.code(),w);
        }
        Map<String,Double> scores=Map.of();
        if (hybrid && !embeddingFailed.get()) {
            try { scores=semanticScores(q); }
            catch (RuntimeException | LinkageError unavailable) {
                if (embeddingFailed.compareAndSet(false, true)) {
                    LOG.warn("向量检索异常，本实例在重启前仅使用词法检索 {}", unavailable.getClass().getSimpleName());
                }
            }
        }
        var dense=scores.entrySet().stream().sorted(Map.Entry.<String,Double>comparingByValue().reversed()
                .thenComparing(Map.Entry::getKey)).toList();
        var candidates=new HashSet<>(weights.keySet());
        // 没有明确业务词时，仅接受明显领先的相似项，避免未知指标得到无关答案。
        if(dense.size()>=2 && dense.get(0).getValue()>=0.64 &&
                dense.get(0).getValue()-dense.get(1).getValue()>=0.045)
            candidates.add(dense.get(0).getKey());
        if(candidates.isEmpty()) return List.of();
        try(var analyzer=new StandardAnalyzer(); var stream=analyzer.tokenStream("body",q)) {
            var term=stream.addAttribute(org.apache.lucene.analysis.tokenattributes.CharTermAttribute.class);
            stream.reset();
            while(stream.incrementToken()) if(terms.size()<64) terms.add(term.toString());
            stream.end();
            var query=new BooleanQuery.Builder();
            terms.forEach(t->query.add(new TermQuery(new Term("body",t)),BooleanClause.Occur.SHOULD));
            var ranks=new HashMap<String,Double>();
            int rank=0;
            for(var hit:searcher.search(query.build(),cards.size()).scoreDocs){
                String id=reader.storedFields().document(hit.doc).get("code");
                ranks.put(id,1.0/(60+(++rank)));
            }
            rank=0;
            for(var entry:dense)
                ranks.merge(entry.getKey(),1.0/(60+(++rank)),Double::sum);
            return cards.stream().filter(c->candidates.contains(c.code()) && compatible(c,q))
                    .sorted(Comparator.comparingDouble((Card c)->ranks.getOrDefault(c.code(),0.0)+0.002*weights.getOrDefault(c.code(),0)).reversed())
                    .limit(3).toList();
        } catch(IOException ex) { throw new UncheckedIOException(ex); }
    }

    public String context(String text) {
        return find(text).stream().map(c->"["+c.code()+"] "+c.title()+" "+c.description()).collect(Collectors.joining("\n"));
    }
    @PreDestroy public void close() throws IOException {reader.close();directory.close();}
}
