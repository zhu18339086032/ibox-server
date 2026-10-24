package com.ibox.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibox.constants.UrlConstant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * iBox明文认证接口客户端。
 * 登录接口不是业务加密接口，因此不能复用 IboxClient 的加密 POST。
 */
@Slf4j
@Component
public class IboxAuthClient {

    private final RestTemplate restTemplate = new RestTemplate();
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 使用手机号和短信验证码登录。
     *
     * @return 登录响应中的 data 节点
     */
    public JsonNode login(String phoneNumber, String code) {
        Map<String, String> request = new HashMap<>();
        request.put("phoneNumber", phoneNumber);
        request.put("code", code);

        HttpHeaders headers = new HttpHeaders();
        headers.set("user-agent", "Dart/3.11 (dart:io)");
        headers.set("platform-type", "0");
        headers.set("accept-encoding", "gzip");
        headers.set("content-type", "application/json");
        headers.set("msg-id", "b116e31e-22ce-56d7-8e01-22e8dc4f1a76_iOS");
        headers.set("x-installation-id", "ins_52e61a22c345d140b08cd27826b75d07");
        headers.set("accept", "application/json");
        headers.set("app-version-number", "30013");
        headers.set("host", "sail-api.ibox.art");
        headers.set("app-version", "3.0.13");
        headers.set("device-id", " dev_2f2958"+ UUID.randomUUID());
        try {
            String body = restTemplate.postForObject(
                    UrlConstant.LOGIN_VERIFY_URL,
                    new HttpEntity<>(request, headers),
                    String.class
            );
            if (body == null || body.isBlank()) {
                throw new IllegalStateException("iBox登录返回为空");
            }
            JsonNode root = objectMapper.readTree(body);
            if (!root.path("code").isNumber() || root.path("code").asInt() != 0) {
                String message = root.path("message").asText(root.path("msg").asText("iBox登录失败"));
                throw new IllegalStateException(message);
            }
            JsonNode data = root.get("data");
            if (data == null || data.path("token").asText().isBlank() || data.path("refreshToken").asText().isBlank()) {
                throw new IllegalStateException("iBox登录响应缺少Token");
            }
            return data;
        } catch (RestClientException e) {
            throw new IllegalStateException("调用iBox登录接口失败", e);
        } catch (Exception e) {
            if (e instanceof IllegalStateException illegalStateException) {
                throw illegalStateException;
            }
            throw new IllegalStateException("解析iBox登录响应失败", e);
        }
    }
}
