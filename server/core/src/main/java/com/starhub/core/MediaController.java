package com.starhub.core;

import com.starhub.common.file.ImageStorage;

import com.starhub.common.ApiResponse;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
public class MediaController {
    private final ImageStorage storage;
    private final PublishingMapper db;

    public MediaController(ImageStorage storage, PublishingMapper db) {
        this.storage=storage;
        this.db=db;
    }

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
                double ratio=Math.min(1,1920d/Math.max(w,h));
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

    @PostMapping("/api/v1/media")
    public ApiResponse<Listing.Image> upload(@AuthenticationPrincipal StudentSession student,
            @RequestParam("file") MultipartFile file,@RequestAttribute String requestId) throws IOException {
        if(file.getSize()>5L*1024*1024) throw new ResponseStatusException(PAYLOAD_TOO_LARGE,"图片超过 5 MiB");
        String id=UUID.randomUUID().toString().replace("-","");
        try (var source=file.getInputStream()) {
            db.saveMedia(id,student.userId(),storage.write(id,normalize(source)));
        }
        return ApiResponse.ok(Listing.Image.of(id),requestId);
    }

    @GetMapping("/api/v1/media/{id}")
    public ResponseEntity<byte[]> read(@AuthenticationPrincipal StudentSession student,@PathVariable String id) {
        return image(id,db.readable(id,student.userId()));
    }

    @GetMapping("/internal/admin/media/{id}")
    public ResponseEntity<byte[]> review(@PathVariable String id) {
        return image(id,db.reviewable(id));
    }

    private ResponseEntity<byte[]> image(String id,String backend) {
        if (backend==null || !id.matches("[a-f0-9]{32}"))
            throw new ResponseStatusException(NOT_FOUND,"图片不可见");
        try {
            return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(storage.read(id,backend));
        } catch (IOException ex) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE,"图片暂时无法读取");
        }
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<ApiResponse<Void>> failedUpload() {
        return ResponseEntity.status(503).body(ApiResponse.error(503,"图片存储暂不可用",null));
    }
}
