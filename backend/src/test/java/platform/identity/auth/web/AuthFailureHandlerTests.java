package platform.identity.auth.web;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import platform.identity.auth.CredentialReadException;
import platform.identity.auth.SessionSaveException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

// 登录失败处理器：验证每种异常映射成正确的错误码和状态码。
class AuthFailureHandlerTests {

    private final ObjectMapper mapper = new ObjectMapper();
    private final AuthFailureHandler handler = new AuthFailureHandler(mapper);

    private MockHttpServletResponse call(AuthenticationException exception) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("requestId", "req-1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.onAuthenticationFailure(request, response, exception);
        return response;
    }

    @Test
    void badCredentialsMapsToInvalidCredentials() throws Exception {
        MockHttpServletResponse response = call(new BadCredentialsException("bad"));

        assertThat(response.getStatus()).isEqualTo(401);
        JsonNode body = mapper.readTree(response.getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(body.get("message").asText()).isEqualTo("无法登录，请检查用户名、密码或联系管理员");
        assertThat(body.get("request_id").asText()).isEqualTo("req-1");
        assertThat(body.has("errors")).isFalse();
    }

    @Test
    void sessionSaveFailureMapsTo503() throws Exception {
        MockHttpServletResponse response = call(new SessionSaveException(new RuntimeException("boom")));

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(mapper.readTree(response.getContentAsString()).get("code").asText())
                .isEqualTo("SESSION_SAVE_FAILED");
    }

    @Test
    void credentialReadFailureMapsTo503() throws Exception {
        MockHttpServletResponse response = call(new CredentialReadException(new RuntimeException("boom")));

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(mapper.readTree(response.getContentAsString()).get("code").asText())
                .isEqualTo("CREDENTIAL_READ_FAILED");
    }

    @Test
    void validationFailureIncludesFieldErrors() throws Exception {
        LoginValidationException exception = new LoginValidationException(
                "VALIDATION_FAILED", "请检查账号信息。", 400,
                List.of(new ErrorResponses.FieldError("username", "INVALID_FORMAT", "请移除用户名首尾的空白和其中的控制字符。")));

        MockHttpServletResponse response = call(exception);

        assertThat(response.getStatus()).isEqualTo(400);
        JsonNode body = mapper.readTree(response.getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(body.get("errors").get(0).get("field").asText()).isEqualTo("username");
        assertThat(body.get("errors").get(0).get("code").asText()).isEqualTo("INVALID_FORMAT");
    }
}
