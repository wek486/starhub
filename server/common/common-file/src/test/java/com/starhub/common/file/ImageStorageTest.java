package com.starhub.common.file;

import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.*;
import static org.junit.jupiter.api.Assertions.*;

class ImageStorageTest {
    @Test void fileRoundTrip(@TempDir Path dir) throws Exception {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test",Map.of(
            "STARHUB_STORAGE","local","STARHUB_UPLOAD_DIR",dir.toString())));
        var storage = new ImageStorage(env);
        try {
            String id = "a".repeat(32);
            byte[] bytes = {1,2,3};
            assertEquals("local",storage.write(id,bytes));
            assertArrayEquals(bytes,Files.readAllBytes(dir.resolve(id+".jpg")));
            assertArrayEquals(bytes,storage.read(id,"local"));
            assertThrows(IOException.class,()->storage.read("../unknown","local"));
            assertThrows(IOException.class,()->storage.read(id,"oss"));
        } finally {storage.destroy();}
    }
}
