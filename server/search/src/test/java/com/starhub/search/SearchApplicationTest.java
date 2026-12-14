package com.starhub.search;

import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class SearchApplicationTest {
    private final StandardEnvironment env=new StandardEnvironment();
    private final HashMap<String,Object> config=new HashMap<>();

    SearchApplicationTest() {
        env.getPropertySources().addFirst(new MapPropertySource("test",config));
    }

    @Test void updatesLimitWithoutRestartAndBoundsInvalidValues() {
        config.put("starhub.search.limit","3");
        assertEquals(3,SearchApplication.resultLimit(env));
        config.put("starhub.search.limit","200");
        assertEquals(100,SearchApplication.resultLimit(env));
        config.put("starhub.search.limit","0");
        assertEquals(1,SearchApplication.resultLimit(env));
        config.put("starhub.search.limit","invalid");
        assertEquals(100,SearchApplication.resultLimit(env));
    }

    @Test void replicaDoesNotConsumeOrRebuild() throws Exception {
        String key="k".repeat(32);
        config.put("starhub.search.replica","true");
        config.put("STARHUB_INTERNAL_KEY",key);
        config.put("spring.rabbitmq.host","127.0.0.1");
        config.put("spring.rabbitmq.port","1");
        config.put("spring.rabbitmq.username","test");
        config.put("spring.rabbitmq.password","test");
        config.put("spring.rabbitmq.virtual-host","/");
        var replica=new SearchApplication(env,null,new ObjectMapper());
        replica.consume();
        assertEquals(403,assertThrows(ResponseStatusException.class,()->replica.rebuild(key))
            .getStatusCode().value());
        replica.stop();
    }
}
