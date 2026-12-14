package com.starhub.core;

import java.time.LocalDateTime;
import java.util.*;
import com.fasterxml.jackson.annotation.*;

public record Listing(String id, String title, String description, long priceCent,
                      String categoryId, String categoryName, LocalDateTime publishedAt,
                      String status, int version, String reason, String campusId, String sellerId,
                      @JsonIgnore String imageKeys) {
    public record Image(String id, String url) {
        static Image of(String id) { return new Image(id, "/api/v1/media/" + id); }
    }

    @JsonProperty("images")
    public List<Image> images() {
        return imageKeys == null ? List.of() : Arrays.stream(imageKeys.split(",")).map(Image::of).toList();
    }
}
