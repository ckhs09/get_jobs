package com.getjobs.application.controller;

import com.getjobs.application.service.AiWorkbenchClient;
import com.getjobs.application.service.AiService;
import com.getjobs.application.service.AiRequestException;
import com.getjobs.application.entity.AiEntity;
import com.getjobs.worker.boss.Boss;
import org.springframework.web.bind.annotation.*;
import java.util.*;

/** Local-only form operations. No configuration save, DB, quota or browser dependency. */
@RestController
@RequestMapping("/api/ai/workbench")
public class AiWorkbenchController {
    @PostMapping("/{operation}")
    public Map<String,Object> run(@PathVariable String operation, @RequestBody Map<String,String> form) {
        long started = System.nanoTime();
        Map<String,Object> out = new LinkedHashMap<>();
        String key = form.getOrDefault("apiKey", "");
        out.put("channel", "fallback".equals(form.get("channel")) ? "备用" : "主");
        out.put("model", AiWorkbenchClient.safe(form.getOrDefault("model", ""), key));
        AiWorkbenchClient client = new AiWorkbenchClient(false,5000,20000,"preview".equals(operation) ? 90000 : 25000);
        try {
            if (!"true".equals(form.get("keyConfirmed"))) throw new IllegalArgumentException("请确认此 Key 对应当前服务。");
            if (form.values().stream().anyMatch(v -> v != null && v.length() > 100000)) throw new IllegalArgumentException("输入内容过长。");
            String base = form.getOrDefault("baseUrl", ""), model = form.getOrDefault("model", "");
            switch (operation) {
                case "models" -> { out.put("models", client.models(base,key)); out.put("requestOk",true); }
                case "test" -> {
                    if (!"true".equals(form.get("consent"))) throw new IllegalArgumentException("请先确认可能产生少量费用。");
                    out.put("reply", client.test(base,key,model)); out.put("requestOk",true);
                }
                case "preview" -> {
                    if (!"true".equals(form.get("consent"))) throw new IllegalArgumentException("请先确认向所选服务发送当前简历与岗位内容。");
                    if (form.getOrDefault("resume", "").isBlank() || form.getOrDefault("jd", "").isBlank())
                        throw new IllegalArgumentException("预览需要当前简历和岗位描述。");
                    AiEntity ai = new AiEntity(); ai.setIntroduce(form.get("resume")); ai.setPrompt(form.getOrDefault("prompt", ""));
                    AiService isolated = new AiService(null,null) {
                        @Override public AiEntity getAiConfig() { return ai; }
                        @Override public String sendRequest(String content) { return sendRequest(content,700); }
                        @Override public String sendRequest(String content, Integer tokens) {
                            try { return client.complete(base,key,model,content,tokens == null ? 700 : tokens); }
                            catch (AiWorkbenchClient.Failure e) {
                                throw new AiRequestException(e.category + ": " + e.getMessage(),e.status,false,false,0);
                            }
                        }
                    };
                    out.putAll(Boss.previewOnly(isolated,form.getOrDefault("reference",""),form.getOrDefault("keyword",""),
                            form.getOrDefault("company",""),form.getOrDefault("title",""),form.get("jd")));
                    out.put("requestOk",client.lastFailure == null && client.successfulRequests > 0);
                    out.put("diagnostic", "HTTP 成功次数：" + client.successfulRequests
                            + "\n原规则诊断：" + out.getOrDefault("diagnostic", ""));
                    if (client.lastFailure != null) { out.put("category",client.lastFailure.category); out.put("detail",client.lastFailure.getMessage()); }
                }
                default -> throw new IllegalArgumentException("未知操作。");
            }
            out.putIfAbsent("category","OK");
        } catch (AiWorkbenchClient.Failure e) {
            out.put("requestOk",false); out.put("category",e.category); out.put("detail",e.getMessage());
        } catch (IllegalArgumentException e) {
            out.put("requestOk",false); out.put("category","INVALID_CONFIG"); out.put("detail",e.getMessage());
        } catch (Exception e) {
            out.put("requestOk",false); out.put("category","INTERNAL"); out.put("detail","本地处理失败；未将其视为服务连接失败。");
        }
        out.replaceAll((k,v) -> v instanceof String ? AiWorkbenchClient.safe((String)v,key) : v);
        out.put("elapsedMs",(System.nanoTime()-started)/1000000L);
        return out;
    }
}