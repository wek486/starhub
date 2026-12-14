package com.ruoyi.starhub;

import com.ruoyi.common.core.domain.AjaxResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import javax.sql.DataSource;

@RestController
public class CampusController {
    private final JdbcTemplate db;

    public CampusController(DataSource dataSource) {
        this.db = new JdbcTemplate(dataSource);
    }

    @GetMapping("/starhub/campus")
    @PreAuthorize("@ss.hasPermi('starhub:campus:list')")
    public AjaxResult campuses() {
        return AjaxResult.success(db.queryForList(
            "SELECT campus_id AS id, campus_name AS name FROM starhub_campus_scope ORDER BY campus_id"));
    }
}
