package com.starhub.marketing;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

final class DiningImage {
    // Inspect the encoded dimensions before decoding. Re-encoding discards original metadata.
    static byte[] normalize(InputStream source) {
        try (var input=new MemoryCacheImageInputStream(source)) {
            var readers=ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException();
            var reader=readers.next();
            try {
                String format=reader.getFormatName();
                if (!format.equalsIgnoreCase("jpeg") && !format.equalsIgnoreCase("png")) throw new IOException();
                reader.setInput(input,true,true);
                int w=reader.getWidth(0), h=reader.getHeight(0);
                if (w>6000 || h>6000 || (long)w*h>12000000L)
                    throw new ResponseStatusException(BAD_REQUEST,"图片最长边不超过 6000，最多 1200 万像素");
                double ratio=Math.min(1,720d/Math.max(w,h));
                var output=new BufferedImage(Math.max(1,(int)(w*ratio)),Math.max(1,(int)(h*ratio)),BufferedImage.TYPE_INT_RGB);
                Graphics2D g=output.createGraphics();
                try {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.drawImage(reader.read(0),0,0,output.getWidth(),output.getHeight(),Color.WHITE,null);
                } finally {g.dispose();}
                var bytes=new ByteArrayOutputStream();
                ImageIO.write(output,"jpeg",bytes);
                return bytes.toByteArray();
            } finally {reader.dispose();}
        } catch (IOException | IllegalArgumentException ex) {
            throw new ResponseStatusException(BAD_REQUEST,"仅支持有效的 PNG 和 JPEG 图片");
        }
    }
}
