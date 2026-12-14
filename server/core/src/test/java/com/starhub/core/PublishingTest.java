package com.starhub.core;

import java.awt.image.BufferedImage;
import java.io.*;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class PublishingTest {
    @Test void rejectsBadFieldsAndDuplicateMedia() {
        var repeated=List.of("0".repeat(32),"0".repeat(32));
        assertThrows(IllegalArgumentException.class,()->new PublishingService.Form("教材","备注",1,10,repeated,0));
        assertThrows(IllegalArgumentException.class,()->new PublishingService.Form("教材","备注",1,0,List.of(),0));
        assertThrows(IllegalArgumentException.class,()->new PublishingService.Form("教材","备注",1,1,List.of("../x"),0));
        var form=new PublishingService.Form(" 教材 "," 备注 ",1,1,List.of(),0);
        assertEquals("教材",form.title());
        assertEquals("备注",form.description());
    }

    @Test void rejectsNonImageAndOversizedDimensions() throws Exception {
        assertThrows(ResponseStatusException.class,()->MediaController.normalize(new ByteArrayInputStream("bad".getBytes())));
        assertThrows(ResponseStatusException.class,()->MediaController.normalize(png(6001)));
    }

    @Test void resizesAndTranscodesPng() throws Exception {
        byte[] out=MediaController.normalize(png(2000));
        assertEquals(0xff,out[0]&255);
        assertEquals(0xd8,out[1]&255);
        assertEquals(1920,ImageIO.read(new ByteArrayInputStream(out)).getWidth());
    }

    private ByteArrayInputStream png(int width) throws IOException {
        var out=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width,4,BufferedImage.TYPE_INT_ARGB),"png",out);
        return new ByteArrayInputStream(out.toByteArray());
    }
}
