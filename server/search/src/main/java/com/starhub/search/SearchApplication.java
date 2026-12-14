package com.starhub.search;

import com.starhub.common.EventInbox;
import com.starhub.common.SearchContract;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.*;
import static java.util.Map.of;

@EnableScheduling
@SpringBootApplication
@RestController
public class SearchApplication {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(SearchApplication.class);
    public static void main(String[] args) { SpringApplication.run(SearchApplication.class,args); }

    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final EventInbox inbox;
    private final String key, es, alias;
    private final Environment env;
    private final boolean replica;
    private volatile boolean ready;
    private long retryAfter;
    private String candidate;

    public SearchApplication(Environment env, JdbcTemplate db, ObjectMapper json) {
        this.env=env;
        replica=env.getProperty("starhub.search.replica",Boolean.class,false);
        this.db=db;
        this.json=json;
        key=env.getRequiredProperty("STARHUB_INTERNAL_KEY");
        es=env.getProperty("STARHUB_ES","http://127.0.0.1:9201");
        alias=env.getProperty("STARHUB_INDEX","starhub-listings-v06");
        if (!alias.matches("[a-z][a-z0-9-]+") || key.length()<32) throw new IllegalArgumentException();
        inbox=new EventInbox(env::getRequiredProperty,"starhub.search","ListingChanged");
    }

    @jakarta.annotation.PreDestroy
    void stop(){ inbox.close(); }

    private JsonNode call(String method,String path,Object body) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(es+"/"+path)).timeout(Duration.ofSeconds(4))
            .header("Content-Type","application/json").method(method,body==null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        var result=json.readTree(response.body());
        if (response.statusCode()==409 && "version_conflict_engine_exception".equals(result.at("/error/type").asString()))
            return result;
        if (response.statusCode()==404 && (path.startsWith("_alias/") || path.equals(candidate))) return null;
        if (response.statusCode()==400 && path.contains("/_doc/") &&
                "document_parsing_exception".equals(result.at("/error/type").asString()))
            throw new IllegalArgumentException("Invalid listing document");
        if (response.statusCode()>=300) throw new IllegalStateException("ES "+response.statusCode()+" "+result.at("/error/type"));
        return result;
    }

    private JsonNode document(JsonNode item) {
        long id=item.path("id").asLong(), version=item.path("version").asLong();
        String status=item.path("status").asString();
        if(id<=0 || version<=0 || item.path("campusId").asLong()<=0 || status.isBlank())
            throw new IllegalArgumentException("Invalid listing");
        var document=json.createObjectNode();
        document.put("id",id).put("version",version).put("campusId",item.path("campusId").asString()).put("status",status);
        if ("ON_SALE".equals(status)) {
            for(String field:List.of("title","description","priceCent","categoryId","publishedAt"))
                document.set(field,item.get(field));
        }
        return document;
    }

    private void index(String target,JsonNode item) throws Exception {
        var document=document(item);
        call("PUT",target+"/_doc/"+document.get("id").asLong()+"?version_type=external&version="+document.get("version").asLong()+
            "&require_alias="+target.equals(alias),document);
    }

    private void bulkIndex(String target,List<Map<String,Object>> batch) throws Exception {
        var lines=new StringBuilder();
        for (var row:batch) {
            var doc=document(json.valueToTree(row));
            var action=of("index",of("_id",doc.get("id").asLong(),"version",doc.get("version").asLong(),"version_type","external"));
            lines.append(json.writeValueAsString(action)).append('\n');
            lines.append(json.writeValueAsString(doc)).append('\n');
        }
        var request=HttpRequest.newBuilder(URI.create(es+"/"+target+"/_bulk")).timeout(Duration.ofSeconds(30))
            .header("Content-Type","application/x-ndjson").POST(HttpRequest.BodyPublishers.ofString(lines.toString())).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        var items=json.readTree(response.body()).path("items");
        if(response.statusCode()!=200 || items.size()!=batch.size()) throw new IllegalStateException("Incomplete bulk response");
        for(var item:items) {
            int status=item.at("/index/status").asInt();
            if(status==200 || status==201) continue;
            if(status==409 && "version_conflict_engine_exception".equals(item.at("/index/error/type").asString())) continue;
            throw new IllegalStateException("Index rebuild failed: "+status+" "+item.at("/index/error/type"));
        }
    }

    @Scheduled(fixedDelay=600)
    synchronized void consume() throws Exception {
        if (replica) return;
        if (!ready) {
            if (System.currentTimeMillis()<retryAfter) return;
            retryAfter=System.currentTimeMillis()+15000;
            if (call("GET","_alias/"+alias,null)==null) rebuild(key);
            else if (schema()>=ListingQuery.SCHEMA) ready=true;
            else {
                log.warn("Existing alias {} requires an explicit rebuild",alias);
                return;
            }
        }
        inbox.poll(bytes -> {
            JsonNode item;
            try {
                var event=json.readTree(bytes);
                item=event.required("payload");
                if (!"ListingChanged".equals(event.required("type").asString()) ||
                        event.required("schemaVersion").asInt()!=1 ||
                        event.required("aggregateId").asLong()!=item.required("id").asLong() ||
                        event.required("version").asLong()!=item.required("version").asLong() ||
                        event.required("campusId").asLong()!=item.required("campusId").asLong() ||
                        !Set.of("DRAFT","PENDING","REJECTED","ON_SALE","RESERVED","SOLD")
                            .contains(item.required("status").asString())) throw new IllegalArgumentException();
                if ("ON_SALE".equals(item.get("status").asString())) {
                    if (!item.required("title").isString() || !item.required("description").isString() ||
                            !item.required("priceCent").isIntegralNumber() || item.get("priceCent").asLong()<0 ||
                            item.required("categoryId").asLong()<=0) throw new IllegalArgumentException();
                    java.time.LocalDateTime.parse(item.required("publishedAt").asString());
                }
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid listing event",invalid);
            }
            index(alias,item);
            log.info("indexed listing={} version={} status={}",item.get("id").asLong(),item.get("version").asLong(),item.get("status").asString());
        });
    }

    private void authorize(String token){
        if(token==null || !java.security.MessageDigest.isEqual(key.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                token.getBytes(java.nio.charset.StandardCharsets.UTF_8))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    // One consumer per local deployment. Messages arriving during the scan stay in the durable queue.
    @PostMapping("/internal/rebuild")
    synchronized Map<String,Object> rebuild(@RequestHeader("X-Internal-Key") String token) throws Exception {
        authorize(token);
        if (replica) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        // A failed scan can resume on the same staging index. A timed-out alias swap
        // may already have committed, so never write a new scan into a live alias.
        var staging=candidate==null ? null : call("GET",candidate,null);
        if (staging!=null && staging.path(candidate).path("aliases").has(alias)) {
            candidate=null;
            staging=null;
        }
        if (candidate==null) candidate=alias+"-"+UUID.randomUUID();
        String target=candidate;
        if (staging==null) call("PUT",target,of("settings",of("number_of_replicas",0),
            "mappings",ListingQuery.mappings()));
        long last=0, count=0;
        while(true){
            var batch=db.queryForList("""
                SELECT id,version,campus_id AS campusId,status,title,description,category_id AS categoryId,
                       price_cent AS priceCent,published_at AS publishedAt
                FROM listing WHERE id>? ORDER BY id LIMIT 200
                """,last);
            if(batch.isEmpty()) break;
            bulkIndex(target,batch);
            last=((Number)batch.getLast().get("id")).longValue();
            count+=batch.size();
        }
        call("POST",target+"/_refresh",null);
        if(call("GET",target+"/_count",null).path("count").asLong()!=count)
            throw new IllegalStateException("Incomplete index");
        var actions=new ArrayList<Object>();
        var old=call("GET","_alias/"+alias,null);
        if(old!=null) for(String name:old.propertyNames())
            actions.add(of("remove",of("index",name,"alias",alias)));
        actions.add(of("add",of("index",target,"alias",alias)));
        call("POST","_aliases",of("actions",actions));
        candidate=null;
        ready=true;
        return of("index",target,"count",count);
    }

    static int resultLimit(Environment env) {
        try {
            return Math.clamp(Integer.parseInt(env.getProperty("starhub.search.limit","100")),1,100);
        } catch (NumberFormatException invalid) {
            return 100;
        }
    }

    @GetMapping("/internal/search")
    List<Long> search(@RequestHeader("X-Internal-Key") String token,@RequestParam long campus,
                      @RequestParam String q) throws Exception {
        authorize(token);
        if(!replica && !ready) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        int limit=resultLimit(env);
        String pattern="*"+q.replace("\\","\\\\").replace("*","\\*").replace("?","\\?")+"*";
        var filters=List.of(of("term",of("campusId",Long.toString(campus))),of("term",of("status","ON_SALE")));
        var matches=List.of(of("wildcard",of("title.raw",of("value",pattern,"case_insensitive",true))),
                            of("match_phrase",of("description",q)));
        var hits=call("POST",alias+"/_search",of("size",limit,"_source",false,
            "sort",List.of(of("publishedAt","desc"),of("id","desc")),
            "query",of("bool",of("filter",filters,"should",matches,"minimum_should_match",1))));
        var ids=new ArrayList<Long>();
        for(var hit:hits.at("/hits/hits")) ids.add(hit.path("_id").asLong());
        log.info("search instance={} limit={} hits={}",env.getProperty("local.server.port"),limit,ids.size());
        return ids;
    }

    /** Mapping schema of the index behind the alias. Indices created before V0.6 report 1. */
    private int schema() throws Exception {
        var mapping=call("GET",alias+"/_mapping",null);
        if (mapping==null) return 0;
        int lowest=Integer.MAX_VALUE;
        for (String name:mapping.propertyNames())
            lowest=Math.min(lowest,mapping.path(name).path("mappings").path("_meta").path("schema").asInt(1));
        return lowest==Integer.MAX_VALUE ? 0 : lowest;
    }

    record Reply(int status, JsonNode body) {
        boolean ok() { return status<300; }
    }

    /** Like call(), but leaves status handling to the caller (PIT expiry is an expected outcome). */
    private Reply exchange(String method,String path,Object body) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(es+"/"+path)).timeout(Duration.ofSeconds(4))
            .header("Content-Type","application/json").method(method,body==null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        JsonNode result;
        try {
            result=json.readTree(response.body());
        } catch (RuntimeException notJson) {
            result=json.createObjectNode();
        }
        return new Reply(response.statusCode(),result);
    }

    private void available() {
        if(!replica && !ready) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private void close(String pit) {
        if (pit==null) return;
        try {
            exchange("DELETE","_pit",of("id",pit));
        } catch (Exception ignored) {
            // keep_alive releases it shortly anyway
        }
    }

    /** A missing context means the point in time expired, was released, or its index was removed. */
    static boolean expired(Reply reply) {
        if (reply.status()==404) return true;
        String text=reply.body().toString();
        return text.contains("search_context_missing_exception") || text.contains("No search context found");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String,Object> invalid(){ return of("code",400); }

    @PostMapping("/internal/search/listings")
    SearchContract.Page listings(@RequestHeader("X-Internal-Key") String token,
                                 @RequestBody SearchContract.Query query) throws Exception {
        authorize(token);
        available();
        ListingQuery.validate(query,json);
        int limit=resultLimit(env);
        int size=Math.min(query.size(),limit);
        boolean first=query.pit()==null;
        String pit=query.pit();
        if (first) {
            var opened=exchange("POST",alias+"/_pit?keep_alive="+ListingQuery.KEEP_ALIVE,null);
            if (!opened.ok() || !opened.body().path("id").isString())
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            pit=opened.body().path("id").asString();
        }
        Reply reply;
        try {
            reply=exchange("POST","_search",ListingQuery.body(query,size+1,pit,ListingQuery.after(query.after(),json),first));
        } catch (Exception failure) {
            if (first) close(pit);
            throw failure;
        }
        if (!reply.ok()) {
            if (first) close(pit);
            if (!first && expired(reply)) throw new ResponseStatusException(HttpStatus.GONE);
            log.warn("search failed status={} type={}",reply.status(),reply.body().at("/error/type"));
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
        var hits=reply.body().at("/hits/hits");
        var ids=new ArrayList<Long>();
        for(var hit:hits) {
            if (ids.size()==size) break;
            ids.add(hit.path("_id").asLong());
        }
        // Elasticsearch may return a new id for the same point in time. Always carry the newest.
        String next=reply.body().path("pit_id").isString() ? reply.body().path("pit_id").asString() : pit;
        boolean more=hits.size()>size;
        String after=more ? json.writeValueAsString(hits.get(size-1).path("sort")) : null;
        if (!more) close(next);
        Long total=first ? reply.body().at("/hits/total/value").asLong() : null;
        log.info("search instance={} limit={} hits={}",env.getProperty("local.server.port"),limit,ids.size());
        return new SearchContract.Page(ids,more?next:null,after,more,size,total);
    }

    @PostMapping("/internal/search/suggest")
    List<Long> suggest(@RequestHeader("X-Internal-Key") String token,
                       @RequestBody SearchContract.Suggest request) throws Exception {
        authorize(token);
        available();
        String q=ListingQuery.normalize(request.q());
        if (request.campus()<=0 || q.isEmpty() || q.length()>SearchContract.MAX_QUERY)
            throw new IllegalArgumentException("suggest");
        var hits=call("POST",alias+"/_search",ListingQuery.suggest(request,Math.clamp(request.size(),1,10)));
        var ids=new ArrayList<Long>();
        for(var hit:hits.at("/hits/hits")) ids.add(hit.path("_id").asLong());
        return ids;
    }

    @PostMapping("/internal/search/release")
    void release(@RequestHeader("X-Internal-Key") String token,
                 @RequestBody SearchContract.Release request) {
        authorize(token);
        if (request.pit()==null || request.pit().length()>4096) throw new IllegalArgumentException("pit");
        close(request.pit());
    }
}
