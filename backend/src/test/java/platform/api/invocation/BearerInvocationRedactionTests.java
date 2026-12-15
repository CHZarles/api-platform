package platform.api.invocation;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import platform.api.ApiInputs.InvocationMethod;
import platform.api.PathTemplate;
import platform.api.UpstreamToken;
import platform.api.invocation.InvocationModels.AdmittedCall;
import platform.api.invocation.InvocationModels.PublishedInvocation;

import static org.assertj.core.api.Assertions.assertThat;

class BearerInvocationRedactionTests {
    // 版本和已受理调用的诊断不得泄露 Token、上游原点或请求参数。
    @Test
    void hidesPublishedCredentialAndRequestTarget() {
        String secret = UUID.randomUUID().toString();
        String query = UUID.randomUUID().toString();
        URI origin = URI.create("https://private.example.test");
        var published = new PublishedInvocation(UUID.randomUUID(), 1, InvocationMethod.GET, origin,
                PathTemplate.parse("/stock"), List.of(), 5, Optional.of(UpstreamToken.parse(secret).orElseThrow()));
        var call = new AdmittedCall(UUID.randomUUID(), 1, published, origin.resolve("/stock?q=" + query), Optional.empty());
        var sensitive = List.of(secret, origin.getHost(), query);
        for (var value : List.of(published, call)) {
            assertThat(sensitive.stream().noneMatch(value.toString()::contains))
                    .as("Redacted %s", value.getClass().getSimpleName()).isTrue();
        }
    }
}
