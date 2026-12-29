package io.harnessdg.auth.controller;

import io.harnessdg.auth.service.AdminService;
import io.harnessdg.common.model.PageResult;
import io.harnessdg.common.model.Principal;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2")
public class AdminController {
    private final AdminService admin;

    public AdminController(AdminService admin) {
        this.admin = admin;
    }

    @GetMapping("/workspaces")
    public List<Map<String, Object>> listWorkspaces(@RequestAttribute(Principal.ATTR) Principal principal) {
        return admin.listWorkspaces(principal);
    }

    @PostMapping("/workspaces")
    public Map<String, Object> createWorkspace(@RequestAttribute(Principal.ATTR) Principal principal,
                                               @RequestBody Map<String, String> body) {
        return admin.createWorkspace(principal, body);
    }

    @GetMapping("/users")
    public Object listUsers(@RequestAttribute(Principal.ATTR) Principal principal,
                            @RequestParam(defaultValue = "") String q,
                            @RequestParam(required = false) Integer page,
                            @RequestParam(defaultValue = "10") int page_size) {
        var list = admin.listUsers(principal, q);
        if (page != null) {
            return PageResult.slice(list, page, page_size, 10, 100);
        }
        return list;
    }

    @PostMapping("/users")
    public Map<String, Object> createUser(@RequestAttribute(Principal.ATTR) Principal principal,
                                          @RequestBody Map<String, Object> body) {
        return admin.createUser(principal, body);
    }

    @PatchMapping("/users/{uid}")
    public Map<String, Object> updateUser(@RequestAttribute(Principal.ATTR) Principal principal,
                                          @PathVariable long uid, @RequestBody Map<String, Object> body) {
        return admin.updateUser(principal, uid, body);
    }

    @PostMapping("/users/{uid}/unlock")
    public Map<String, Object> unlockUser(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long uid) {
        return admin.unlockUser(principal, uid);
    }

    @PostMapping("/users/{uid}/reset-link")
    public Map<String, Object> resetLink(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long uid) {
        return admin.resetLink(principal, uid);
    }

    @GetMapping("/workspaces/{wid}/members")
    public List<Map<String, Object>> listMembers(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        return admin.listMembers(principal, wid);
    }

    @PutMapping("/workspaces/{wid}/members/{uid}")
    public Map<String, Object> setMemberRoles(@RequestAttribute(Principal.ATTR) Principal principal,
                                              @PathVariable long wid, @PathVariable long uid,
                                              @RequestBody Map<String, Object> body) {
        return admin.setMemberRoles(principal, wid, uid, body);
    }
}
