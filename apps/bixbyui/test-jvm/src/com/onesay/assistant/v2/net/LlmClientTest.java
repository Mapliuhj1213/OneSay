package com.onesay.assistant.v2.net;

import com.onesay.assistant.v2.privacy.Redactor;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** P1-1：共用 LlmClient / LlmResponse —— 解析与 HTTP 行为（本地桩服务，不出网）。 */
public class LlmClientTest {
    static { LlmEndpoints.sTestAllowLoopback = true; }   // 假服务器在 127.0.0.1（http）

    private HttpServer server;
    private volatile int status = 200;
    private volatile String body = "";
    private volatile String lastAuth;
    private volatile String lastReq;

    @Before public void up() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", new HttpHandler() {
            @Override public void handle(HttpExchange ex) {
                try {
                    lastAuth = ex.getRequestHeaders().getFirst("Authorization");
                    lastReq = new String(ex.getRequestBody().readAllBytes(), "UTF-8");
                    byte[] b = body.getBytes("UTF-8");
                    ex.sendResponseHeaders(status, b.length);
                    OutputStream os = ex.getResponseBody();
                    os.write(b);
                    os.close();
                } catch (Exception e) { throw new RuntimeException(e); }
            }
        });
        server.start();
    }

    @After public void down() { server.stop(0); }

    private LlmClient client() {
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
        return new LlmClient(url, new LlmClient.KeyProvider() {
            @Override public String apiKey() { return "k-test"; }
        }, 2000, 2000);
    }

    @Test public void parsesDeepSeekStyle() {
        body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"你好\"}}]}";
        LlmResponse r = client().post("{\"x\":1}");
        assertTrue(r.ok());
        assertEquals("你好", r.content());
        assertEquals("Bearer k-test", lastAuth);
        assertEquals("{\"x\":1}", lastReq);
    }

    @Test public void parsesToolCalls() {
        body = "{\"choices\":[{\"message\":{\"content\":null,\"tool_calls\":[{\"id\":\"c1\",\"function\":{\"name\":\"battery__level\",\"arguments\":\"{}\"}}]}}]}";
        LlmResponse r = client().post("{}");
        assertTrue(r.ok());
        assertNull("content=null 不能变成字符串 null", r.content());
        assertEquals(1, r.toolCalls().length());
    }

    @Test public void parsesDashScopeArrayContent() {
        LlmResponse r = LlmResponse.parse(200,
                "{\"output\":{\"choices\":[{\"message\":{\"content\":[{\"text\":\"打开\"},{\"text\":\"蓝牙\"}]}}]}}");
        assertTrue(r.ok());
        assertEquals("打开蓝牙", r.content());
    }

    @Test public void httpErrorIsFailureWithBody() {
        status = 401; body = "{\"error\":\"bad key\"}";
        LlmResponse r = client().post("{}");
        assertFalse(r.ok());
        assertEquals(401, r.httpCode);
        assertTrue(r.rawBody.contains("bad key"));
    }

    @Test public void garbageIsFailure() {
        assertFalse(LlmResponse.parse(200, "not json").ok());
        assertFalse(LlmResponse.parse(200, "{\"choices\":[]}").ok());
        assertFalse(LlmResponse.parse(200, "").ok());
    }

    @Test public void connectionRefusedIsFailureNotException() {
        LlmClient c = new LlmClient("http://127.0.0.1:1/x", null, 500, 500);
        LlmResponse r = c.post("{}");
        assertFalse(r.ok());
        assertEquals(-1, r.httpCode);
    }

    @Test public void sseDeltaParsing() {
        assertEquals("你好", LlmResponse.deltaOf("data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}"));
        assertEquals("世界", LlmResponse.deltaOf("{\"choices\":[{\"delta\":{\"content\":\"世界\"}}]}"));
        assertNull(LlmResponse.deltaOf("data: {\"choices\":[{\"delta\":{\"content\":null}}]}"));
        assertNull(LlmResponse.deltaOf(": heartbeat"));
        assertNull(LlmResponse.deltaOf("data: [DONE]"));
        assertTrue(LlmResponse.isDoneLine("data: [DONE]"));
    }

    // ★ P0-3 / P0-7：发出前脱敏（纯函数版 —— 本沙箱的 Java 回环 HTTP 被拦截，见下注；post/stream 的接线是同一入口）
    //   注：LoopDiag 实测：本机 HttpServer + HttpURLConnection 回环即报 Invalid Http response；F 批同目录 4 个回环测试
    //   本就失败，与本次改动无关。网络版断言（lastReq / 流式行恢复）待回环可用时再补。
    @Test public void redactRequestBodyRedactsSecrets() {
        Redactor red = new Redactor();
        String req = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"我的手机号 13812345678，邮箱 a@b.com，验证码 123456\"}]}";
        String safe = LlmClient.redactRequestBody(req, red);
        assertFalse("手机号不能出手机", safe.contains("13812345678"));
        assertFalse("邮箱不能出手机", safe.contains("a@b.com"));
        assertFalse("验证码不能出手机", safe.contains("123456"));
        assertTrue(safe.contains("[手机号#1]"));
        assertTrue(safe.contains("[邮箱#1]"));
        assertTrue(safe.contains("[验证码#1]"));
        assertEquals("没有 messages 的体原样返回", "{\"x\":1}", LlmClient.redactRequestBody("{\"x\":1}", new Redactor()));
    }

    // ★ P0-3 / P0-7：Vision 图片块除外 —— text 部分照常脱敏，image_url 部分一字不动
    @Test public void redactRequestBodyLeavesImageUrlPartsAlone() throws Exception {
        String req = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":"
                + "[{\"type\":\"text\",\"text\":\"打我 13812345678\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:image/png;base64,13812345678\"}}]}]}";
        String safe = LlmClient.redactRequestBody(req, new Redactor());
        // 注意：org.json 的 toString() 会把 / 写成 \/，所以按解析后的值断言，而不是按原始子串
        org.json.JSONArray content = new org.json.JSONObject(safe)
                .getJSONArray("messages").getJSONObject(0).getJSONArray("content");
        assertEquals("打我 [手机号#1]", content.getJSONObject(0).getString("text"));
        assertEquals("data:image/png;base64,13812345678",
                content.getJSONObject(1).getJSONObject("image_url").getString("url"));
    }

    // ★ P0-3 / P0-7：回来的 content 与 tool_calls arguments 按同一份映射恢复
    @Test public void restoreResponseRestoresPlaceholders() {
        Redactor red = new Redactor();
        LlmClient.redactRequestBody(
                "{\"messages\":[{\"role\":\"user\",\"content\":\"打 13812345678，邮箱 a@b.com\"}]}", red);
        LlmResponse r = LlmResponse.parse(200,
                "{\"choices\":[{\"message\":{\"content\":\"已打给[手机号#1]，抄送[邮箱#1]。\","
                + "\"tool_calls\":[{\"id\":\"c1\",\"function\":{\"name\":\"phone__call\",\"arguments\":\"{\\\"number\\\":\\\"[手机号#1]\\\"}\"}}]}}]}");
        assertTrue(r.ok());
        LlmClient.restoreResponse(r, red);
        assertEquals("已打给13812345678，抄送a@b.com。", r.content());
        assertTrue(r.toolCalls().toString().contains("13812345678"));
        assertFalse(r.toolCalls().toString().contains("[手机号#1]"));
    }

    @Test public void streamReadsLinesUntilDone() {
        body = "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\n\n"
             + "data: {\"choices\":[{\"delta\":{\"content\":\"b\"}}]}\n\n"
             + "data: [DONE]\n\n"
             + "data: {\"choices\":[{\"delta\":{\"content\":\"NO\"}}]}\n";
        final List<String> got = new ArrayList<String>();
        LlmClient.StreamStatus st = client().stream("{}", new LlmClient.StreamSink() {
            @Override public boolean onLine(String line) {
                String d = LlmResponse.deltaOf(line);
                if (d != null) got.add(d);
                return true;
            }
        });
        assertNull(st.error);
        assertEquals(200, st.httpCode);
        assertEquals("[a, b]", got.toString());
    }
}
