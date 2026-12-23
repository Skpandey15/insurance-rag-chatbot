package com.example.ragchat.web;

import com.example.ragchat.store.AdminAuditRepository;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/admin/audit")
public class AuditController {

    private final AdminAuditRepository audit;

    public AuditController(AdminAuditRepository audit) {
        this.audit = audit;
    }

    @GetMapping
    public List<AdminAuditRepository.Entry> latest(@RequestParam(defaultValue = "100") int limit) {
        return audit.latest(Math.clamp(limit, 1, 1000));
    }
}
