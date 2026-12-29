package io.harnessdg.ai.controller;

import io.harnessdg.ai.service.GovernanceSkillService;
import io.harnessdg.common.model.PageResult;
import io.harnessdg.common.model.Principal;
import java.util.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}/ai/skills")
public class GovernanceSkillController {
    private final GovernanceSkillService skills;

    public GovernanceSkillController(GovernanceSkillService skills) {
        this.skills = skills;
    }

    @GetMapping
    public Object listSkills(@RequestAttribute(Principal.ATTR) Principal principal,
                             @PathVariable long wid,
                             @RequestParam(defaultValue = "") String q,
                             @RequestParam(defaultValue = "") String category,
                             @RequestParam(defaultValue = "") String mode,
                             @RequestParam(defaultValue = "") String state,
                             @RequestParam(defaultValue = "all") String scope,
                             @RequestParam(required = false) Integer page,
                             @RequestParam(defaultValue = "12") int page_size) {
        var list = skills.listSkills(principal, wid, q, category, mode, state, scope);
        if (page != null) {
            return PageResult.slice(list, page, page_size, 12, 100);
        }
        return list;
    }

    @PostMapping
    public Map<String, Object> createSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                           @PathVariable long wid, @RequestBody Map<String, Object> body) {
        return skills.createSkill(principal, wid, body);
    }

    @GetMapping("/{sid}")
    public Map<String, Object> getSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                        @PathVariable long wid, @PathVariable long sid) {
        return skills.getSkill(principal, wid, sid);
    }

    @PutMapping("/{sid}")
    public Map<String, Object> updateSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                           @PathVariable long wid, @PathVariable long sid,
                                           @RequestBody Map<String, Object> body) {
        return skills.updateSkill(principal, wid, sid, body);
    }

    @PostMapping("/{sid}/publish")
    public Map<String, Object> publishSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                            @PathVariable long wid, @PathVariable long sid) {
        return skills.changeState(principal, wid, sid, "PUBLISHED");
    }

    @PostMapping("/{sid}/deprecate")
    public Map<String, Object> deprecateSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable long sid) {
        return skills.changeState(principal, wid, sid, "DEPRECATED");
    }

    @PostMapping("/{sid}/clone")
    public Map<String, Object> cloneSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                          @PathVariable long wid, @PathVariable long sid,
                                          @RequestBody(required = false) Map<String, Object> body) {
        return skills.cloneSkill(principal, wid, sid, body == null ? Map.of() : body);
    }

    @DeleteMapping("/{sid}")
    public Map<String, Object> deleteSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                           @PathVariable long wid, @PathVariable long sid) {
        return skills.deleteSkill(principal, wid, sid);
    }

    @GetMapping("/{sid}/export")
    public ResponseEntity<String> exportSkill(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable long sid) {
        var s = skills.getSkill(principal, wid, sid);
        String md = skills.exportSkillMarkdown(principal, wid, sid);
        String filename = s.get("code") + "-SKILL.md";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.parseMediaType("text/markdown; charset=UTF-8"))
                .body(md);
    }
}
