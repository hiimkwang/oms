package com.oms.module.website.controller;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/** Trang Cài đặt > Đồng bộ website (chỉ ADMIN: nằm dưới /ui/settings/**). Dữ liệu nạp bằng API. */
@Controller
public class WebSyncPageController {

    @GetMapping("/ui/settings/web-sync")
    public String page(Model model) {
        model.addAttribute("activeMenu", "web-sync");
        return "settings/web-sync";
    }
}
