package com.starhub.im;

import com.starhub.common.ApiResponse;
import com.starhub.im.ChatFiles.Progress;
import com.starhub.im.StudentToken.Student;
import com.starhub.im.Views.Attachment;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/im/files")
class FileController {
    private final ChatFiles files;
    private static final Pattern RANGE = Pattern.compile("bytes=([0-9]{1,12})-([0-9]{0,12})");

    FileController(ChatFiles files) { this.files = files; }

    record Start(long conversationId, String name, long size, String sha256) {}

    @PostMapping
    ApiResponse<Progress> begin(@RequestAttribute(ImGuard.STUDENT) Student student,
                                @RequestBody Start start, @RequestAttribute String requestId) {
        return ApiResponse.ok(files.begin(student.userId(),start.conversationId(),start.name(),start.size(),start.sha256()),requestId);
    }

    @GetMapping("/{id}")
    ApiResponse<Progress> progress(@RequestAttribute(ImGuard.STUDENT) Student student,
                                   @PathVariable String id, @RequestAttribute String requestId) {
        return ApiResponse.ok(files.progress(student.userId(),id),requestId);
    }

    @PutMapping(value = "/{id}/parts/{index}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    ApiResponse<Progress> put(@RequestAttribute(ImGuard.STUDENT) Student student,
                              @PathVariable String id, @PathVariable int index, HttpServletRequest req,
                              @RequestAttribute String requestId) throws IOException {
        return ApiResponse.ok(files.put(student.userId(),id,index,req.getInputStream()),requestId);
    }

    @PostMapping("/{id}/complete")
    ApiResponse<Progress> complete(@RequestAttribute(ImGuard.STUDENT) Student student,
                                   @PathVariable String id, @RequestAttribute String requestId) {
        return ApiResponse.ok(files.complete(student.userId(),id),requestId);
    }

    @GetMapping("/{id}/download")
    void download(@RequestAttribute(ImGuard.STUDENT) Student student, @PathVariable String id,
                  HttpServletRequest req, HttpServletResponse res) throws IOException {
        Attachment file = files.download(student.userId(),id);
        long start = 0, end = file.size() - 1;
        res.setHeader("Accept-Ranges","bytes");
        String range = req.getHeader("Range");
        if (range != null) {
            var m = RANGE.matcher(range);
            boolean valid = m.matches();
            if (valid) {
                start = Long.parseLong(m.group(1));
                if (!m.group(2).isEmpty()) end = Math.min(end,Long.parseLong(m.group(2)));
            }
            if (!valid || start > end) {
                res.setStatus(416);
                res.setHeader("Content-Range","bytes */" + file.size());
                return;
            }
            res.setStatus(206);
            res.setHeader("Content-Range","bytes " + start + "-" + end + "/" + file.size());
        }
        res.setHeader("X-Content-Type-Options","nosniff");
        res.setHeader("Content-Disposition",ContentDisposition.attachment()
                .filename(file.name(),StandardCharsets.UTF_8).build().toString());
        res.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        res.setContentLengthLong(end - start + 1);
        if (!"HEAD".equals(req.getMethod())) files.write(file,start,end,res.getOutputStream());
    }
}
