package com.ibox.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibox.constants.UrlConstant;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** iBox 明文登录接口客户端。 */
@Component
public class IboxAuthClient {

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String deviceId;
    private final String installationId;
    private final String deviceToken;

    public IboxAuthClient() {
        this(new RestTemplate(),
                configuredId("IBOX_AUTH_DEVICE_ID", "dev_"),
                configuredId("IBOX_AUTH_INSTALLATION_ID", "ins_"),
                System.getenv().getOrDefault("IBOX_AUTH_DEVICE_TOKEN", ""));
    }

    IboxAuthClient(RestTemplate restTemplate, String deviceId, String installationId, String deviceToken) {
        this.restTemplate = restTemplate;
        this.deviceId = requireValue(deviceId, "设备 ID");
        this.installationId = requireValue(installationId, "安装 ID");
        this.deviceToken = deviceToken == null ? "" : deviceToken.trim();
    }

    /** 使用短信验证码及后端管理的设备参数登录。 */
    public JsonNode login(String phoneNumber, String code) {
        if (!deviceToken.isBlank()) {
            validateDeviceToken(deviceToken, deviceId, installationId);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.set(HttpHeaders.USER_AGENT, "Dart/3.11 (dart:io)");
        headers.set("platform-type", "0");
        headers.set("app-version", "3.0.13");
        headers.set("app-version-number", "30013");
        headers.set("device-id", deviceId);
        headers.set("x-installation-id", installationId);
        headers.set("x-device-token", deviceToken);
        headers.set("msg-id", UUID.randomUUID() + "_iOS");

        try {
            String body = restTemplate.postForObject(
                    UrlConstant.LOGIN_VERIFY_URL,
                    new HttpEntity<>(Map.of("phoneNumber", phoneNumber, "code", code), headers),
                    String.class);
            if (body == null || body.isBlank()) {
                throw new IllegalStateException("iBox 登录返回为空");
            }
            JsonNode root = objectMapper.readTree(body);
            if (!root.path("code").isNumber() || root.path("code").asInt() != 0) {
                String message = root.path("message").asText(root.path("msg").asText("iBox 登录失败"));
                throw new IllegalStateException("iBox 登录失败：" + message);
            }
            JsonNode data = root.path("data");
            if (data.path("token").asText().isBlank() || data.path("refreshToken").asText().isBlank()) {
                throw new IllegalStateException("iBox 登录响应缺少 token 或 refreshToken，需核对实际响应结构");
            }
            return data;
        } catch (RestClientResponseException e) {
            throw new IllegalStateException("iBox 登录 HTTP " + e.getStatusCode().value()
                    + "：" + responseMessage(e.getResponseBodyAsString(StandardCharsets.UTF_8)), e);
        } catch (RestClientException e) {
            throw new IllegalStateException("调用 iBox 登录接口失败：" + e.getClass().getSimpleName(), e);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("解析 iBox 登录响应失败", e);
        }
    }

    private String requireValue(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("请填写" + label);
        }
        return value.trim();
    }

    private static String configuredId(String key, String prefix) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? prefix + UUID.randomUUID().toString().replace("-", "") : value.trim();
    }

    private void validateDeviceToken(String token, String deviceId, String installationId) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                throw new IllegalArgumentException("设备令牌格式无效");
            }
            JsonNode claims = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
            if (!deviceId.equals(claims.path("sub").asText())
                    || !installationId.equals(claims.path("installationId").asText())) {
                throw new IllegalArgumentException("设备令牌与设备 ID 或安装 ID 不匹配");
            }
            long now = Instant.now().getEpochSecond();
            if (!claims.path("exp").canConvertToLong() || claims.path("exp").asLong() <= now) {
                throw new IllegalArgumentException("设备令牌已过期，请从当前设备获取新令牌");
            }
            if (claims.path("nbf").canConvertToLong() && claims.path("nbf").asLong() > now) {
                throw new IllegalArgumentException("设备令牌尚未生效");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("设备令牌格式无效", e);
        }
    }

    private String responseMessage(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            String message = root.path("message").asText(root.path("msg").asText());
            return message.isBlank() ? "请检查设备凭证和验证码" : message;
        } catch (Exception ignored) {
            return "请检查设备凭证和验证码";
        }
    }
}
