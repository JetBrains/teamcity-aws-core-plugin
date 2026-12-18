package jetbrains.buildServer.clouds.amazon.connector;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.agent.AgentRunningBuild;
import jetbrains.buildServer.agent.BuildAgentConfiguration;
import jetbrains.buildServer.clouds.amazon.connector.HttpAwsCredentialsRefreshClient.RefreshResponse;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams;
import jetbrains.buildServer.util.HTTPRequestBuilder;
import jetbrains.buildServer.util.http.AsyncRequest;
import jetbrains.buildServer.util.ssl.SSLTrustStoreProvider;
import jetbrains.buildServer.xmlrpc.NodeIdHolder;
import org.apache.commons.httpclient.Cookie;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.assertj.core.api.BDDAssertions.then;
import static org.assertj.core.api.BDDAssertions.thenThrownBy;

public class HttpAwsCredentialsRefreshClientTest extends BaseTestCase {
  private static final String REFRESH_REQUEST_ERROR = "The server answered the AWS credentials refresh request with HTTP ";
  private static final String REFRESH_PATH = "/httpAuth" + AwsCredentialsRefreshParams.REFRESH_CONTROLLER_PATH;

  private Map<String, String> myConfigurationParameters;
  private BuildAgentConfiguration myConfiguration;
  private AgentRunningBuild myBuild;
  private NodeIdHolder myNodeIdHolder;
  private KeyStore myTrustStore;
  private SSLTrustStoreProvider myTrustStoreProvider;
  private HttpAwsCredentialsRefreshClient myClient;

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    myConfigurationParameters = new HashMap<>();
    myConfiguration = Mockito.mock(BuildAgentConfiguration.class);
    Mockito.when(myConfiguration.getConfigurationParameters()).thenReturn(myConfigurationParameters);
    Mockito.when(myConfiguration.getServerUrl()).thenReturn("https://teamcity.example/");
    Mockito.when(myConfiguration.getServerConnectionTimeout()).thenReturn(10);

    myNodeIdHolder = Mockito.mock(NodeIdHolder.class, Mockito.CALLS_REAL_METHODS);
    myBuild = Mockito.mock(AgentRunningBuild.class);
    Mockito.when(myBuild.getAgentConfiguration()).thenReturn(myConfiguration);
    Mockito.when(myBuild.getAccessUser()).thenReturn("TeamCityBuildId=42");
    Mockito.when(myBuild.getAccessCode()).thenReturn("accessCode");
    Mockito.when(myBuild.getNodeIdHolder()).thenReturn(myNodeIdHolder);

    myTrustStore = KeyStore.getInstance(KeyStore.getDefaultType());
    myTrustStore.load(null, null);
    myTrustStoreProvider = Mockito.mock(SSLTrustStoreProvider.class);
    Mockito.when(myTrustStoreProvider.getTrustStore()).thenReturn(myTrustStore);
    myClient = new HttpAwsCredentialsRefreshClient(myTrustStoreProvider);
  }

  @Test
  public void request_posts_with_the_build_credentials_and_returns_the_credentials_of_a_success() throws IOException {
    StubbedRequests requests = new StubbedRequests(new CannedResponse(200, "OK", "text/plain", null, "ZW5jb2RlZA==\n"));

    String encodedCredentials = requests.client().requestEncodedCredentials(myBuild);

    then(encodedCredentials).isEqualTo("ZW5jb2RlZA==");
    HTTPRequestBuilder.Request request = requests.myExecutedRequest;
    then(request.getMethod()).isEqualTo("POST");
    then(request.getUri()).isEqualTo(URI.create("https://teamcity.example" + REFRESH_PATH));
    then(request.getCredentials().getUsername()).isEqualTo("TeamCityBuildId=42");
    then(request.getCredentials().getPassword()).isEqualTo("accessCode");
    then(request.isWithPreemptiveAuthentication()).isTrue();
    then(requests.myResponse.myClosed).isTrue();
  }

  @Test
  public void request_answered_not_found_with_the_refresh_header_is_a_permanent_refusal() {
    StubbedRequests requests = new StubbedRequests(new CannedResponse(404, "Not Found", "text/plain", AwsCredentialsRefreshParams.REFRESH_UNAVAILABLE,
                                                                      "The build has no AWS credentials refresh"));

    thenThrownBy(() -> requests.client().requestEncodedCredentials(myBuild))
      .isInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class)
      .hasMessage(REFRESH_REQUEST_ERROR + "404 Not Found: The build has no AWS credentials refresh");
    then(requests.myResponse.myClosed).isTrue();
  }

  @Test
  public void request_answered_not_found_without_the_refresh_header_is_a_temporary_failure() {
    StubbedRequests requests = new StubbedRequests(new CannedResponse(404, "Not Found", "text/html", null, "<html>proxy error page</html>"));

    thenThrownBy(() -> requests.client().requestEncodedCredentials(myBuild))
      .isInstanceOf(IOException.class)
      .isNotInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class)
      .hasMessage(REFRESH_REQUEST_ERROR + "404 Not Found");
  }

  @Test
  public void request_asks_for_plain_text_within_the_server_connection_timeout() throws IOException {
    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getHeaders()).containsEntry("Accept", "text/plain");
    then(request.getTimeoutMS()).isEqualTo(10_000);
  }

  @Test
  public void request_trusts_the_agent_trusted_certificates() throws IOException {
    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getTrustStore()).isSameAs(myTrustStore);
  }

  @Test
  public void request_to_an_http_server_url_keeps_the_scheme_and_port() throws IOException {
    Mockito.when(myConfiguration.getServerUrl()).thenReturn("http://teamcity.example:8111");

    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getUri()).isEqualTo(URI.create("http://teamcity.example:8111" + REFRESH_PATH));
    then(request.isAllowNonSecureConnection()).isTrue();
  }

  @Test
  public void request_uses_the_agent_server_proxy() throws IOException {
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_HOST, "proxy.example");
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_PORT, "3128");
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_LOGIN, "proxyUser");
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_PASSWORD, "proxyPassword");

    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getProxyUri().getHost()).isEqualTo("proxy.example");
    then(request.getProxyUri().getPort()).isEqualTo(3128);
    then(request.getProxyCredentials().getUsername()).isEqualTo("proxyUser");
    then(request.getProxyCredentials().getPassword()).isEqualTo("proxyPassword");
  }

  @Test
  public void request_uses_a_proxy_without_a_port_or_credentials() throws IOException {
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_HOST, "proxy.example");

    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getProxyUri().getHost()).isEqualTo("proxy.example");
    then(request.getProxyUri().getPort()).isEqualTo(-1);
    then(request.getProxyCredentials()).isNull();
  }

  @Test
  public void request_without_a_configured_proxy_connects_directly() throws IOException {
    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getProxyUri()).isNull();
  }

  @Test
  public void request_carries_the_node_id_cookie_of_the_build() throws IOException {
    Mockito.when(myNodeIdHolder.getOwnerNodeId()).thenReturn("node-2");
    Mockito.when(myNodeIdHolder.getExpirationTime()).thenReturn(60);

    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getCookies()).extracting(Cookie::getValue).containsExactly("node-2");
  }

  @Test
  public void request_without_an_owner_node_carries_no_cookie() throws IOException {
    HTTPRequestBuilder.Request request = myClient.createRequest(myBuild);

    then(request.getCookies()).isEmpty();
  }

  @Test
  public void not_found_with_the_refresh_header_tells_that_there_is_nothing_to_refresh() {
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(404, "Not Found", "text/plain", AwsCredentialsRefreshParams.REFRESH_UNAVAILABLE,
                                                                                         body("The build has no AWS credentials refresh"))))
      .isInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class)
      .hasMessageEndingWith(": The build has no AWS credentials refresh");
  }

  @Test
  public void forbidden_with_the_refresh_header_tells_that_there_is_nothing_to_refresh() {
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(403, "Forbidden", "text/plain", AwsCredentialsRefreshParams.REFRESH_UNAVAILABLE,
                                                                                         body("The build did not start with the parameter set to true"))))
      .isInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class)
      .hasMessageEndingWith(": The build did not start with the parameter set to true");
  }

  @Test
  public void not_found_without_the_refresh_header_is_a_temporary_failure() {
    // Such as the error page of a reverse proxy in front of the server.
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(404, "Not Found", "text/html", null, body("<html>proxy error page</html>"))))
      .isInstanceOf(IOException.class)
      .isNotInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class)
      .hasMessage(REFRESH_REQUEST_ERROR + "404 Not Found");
  }

  @Test
  public void forbidden_without_the_refresh_header_is_a_temporary_failure() {
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(403, "Forbidden", "text/html", null, body("<html>proxy error page</html>"))))
      .isInstanceOf(IOException.class)
      .isNotInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class)
      .hasMessage(REFRESH_REQUEST_ERROR + "403 Forbidden");
  }

  @Test
  public void service_unavailable_without_the_refresh_header_is_a_temporary_failure() {
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(503, "Service Unavailable", "text/plain", null, body("Timed out waiting"))))
      .isInstanceOf(IOException.class)
      .isNotInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class)
      .hasMessage(REFRESH_REQUEST_ERROR + "503 Service Unavailable: Timed out waiting");
  }

  @Test
  public void refresh_header_on_another_status_is_a_temporary_failure() {
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(502, "Bad Gateway", "text/plain", AwsCredentialsRefreshParams.REFRESH_UNAVAILABLE, body("STS refused"))))
      .isInstanceOf(IOException.class)
      .isNotInstanceOf(AwsCredentialsRefreshClient.NoCredentialsToRefreshException.class);
  }

  @Test
  public void success_returns_the_trimmed_body() throws IOException {
    then(HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(200, "OK", "text/plain", null, body("ZW5jb2RlZA==\n")))).isEqualTo("ZW5jb2RlZA==");
  }

  @Test
  public void empty_body_throws() {
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(200, "OK", "text/plain", null, body("  "))))
      .isInstanceOf(IOException.class)
      .hasMessageContaining("empty body");
    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(200, "OK", "text/plain", null, null)))
      .isInstanceOf(IOException.class)
      .hasMessageContaining("empty body");
  }

  @Test
  public void oversized_body_throws() {
    String oversized = repeat('A', HttpAwsCredentialsRefreshClient.MAX_CREDENTIALS_BYTES + 1);

    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(200, "OK", "text/plain", null, body(oversized))))
      .isInstanceOf(IOException.class)
      .hasMessageContaining("more than " + HttpAwsCredentialsRefreshClient.MAX_CREDENTIALS_BYTES + " bytes");
  }

  @Test
  public void error_status_throws_with_the_plain_text_reason() {
    InputStream reason = body("Failed to refresh AWS credentials:\n  the role cannot be assumed");

    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(502, "Bad Gateway", "text/plain;charset=UTF-8", null, reason)))
      .isInstanceOf(IOException.class)
      .hasMessage(REFRESH_REQUEST_ERROR + "502 Bad Gateway: Failed to refresh AWS credentials: the role cannot be assumed");
  }

  @Test
  public void error_status_throws_without_an_html_body() {
    InputStream page = body("<html><body>proxy error page</body></html>");

    thenThrownBy(() -> HttpAwsCredentialsRefreshClient.readResponse(new RefreshResponse(502, "Bad Gateway", "text/html;charset=utf-8", null, page)))
      .isInstanceOf(IOException.class)
      .hasMessage(REFRESH_REQUEST_ERROR + "502 Bad Gateway");
  }

  @Test
  public void long_error_reason_is_truncated() {
    String reason = HttpAwsCredentialsRefreshClient.errorReason(repeat('x', HttpAwsCredentialsRefreshClient.MAX_ERROR_REASON_CHARS + 100));

    then(reason).hasSize(HttpAwsCredentialsRefreshClient.MAX_ERROR_REASON_CHARS + "...".length()).endsWith("...");
  }

  @Test
  public void refresh_url_handles_trailing_slash() {
    then(HttpAwsCredentialsRefreshClient.refreshUrl("http://tc:8111")).isEqualTo("http://tc:8111/httpAuth/awsCredentials/refreshBuildCredentials.html");
    then(HttpAwsCredentialsRefreshClient.refreshUrl("http://tc:8111/")).isEqualTo("http://tc:8111/httpAuth/awsCredentials/refreshBuildCredentials.html");
    then(HttpAwsCredentialsRefreshClient.refreshUrl("https://tc.example/ctx")).isEqualTo("https://tc.example/ctx/httpAuth/awsCredentials/refreshBuildCredentials.html");
  }

  /**
   * Answers the client's request with a response the test sets, and records the request the client executes.
   */
  private final class StubbedRequests implements HTTPRequestBuilder.RequestHandler {
    private final StubbedResponse myResponse;
    private HTTPRequestBuilder.Request myExecutedRequest;

    private StubbedRequests(@NotNull final CannedResponse response) {
      myResponse = new StubbedResponse(response);
    }

    @NotNull
    private HttpAwsCredentialsRefreshClient client() {
      return new HttpAwsCredentialsRefreshClient(myTrustStoreProvider, this);
    }

    @NotNull
    @Override
    public HTTPRequestBuilder.Response doSyncRequest(@NotNull final HTTPRequestBuilder.Request request) {
      myExecutedRequest = request;
      return myResponse;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void doRequest(@NotNull final HTTPRequestBuilder.Request request) {
      throw new UnsupportedOperationException();
    }

    @NotNull
    @Override
    public CompletableFuture<HTTPRequestBuilder.Response> doAsyncRequest(@NotNull final AsyncRequest request) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class StubbedResponse implements HTTPRequestBuilder.Response {
    @NotNull
    private final CannedResponse myCanned;
    @NotNull
    private final InputStream myBody;
    private boolean myClosed;

    private StubbedResponse(@NotNull final CannedResponse canned) {
      myCanned = canned;
      myBody = body(canned.myBody);
    }

    @NotNull
    @Override
    public URI getUri() {
      return URI.create("https://teamcity.example" + REFRESH_PATH);
    }

    @Override
    public InputStream getContentStream() {
      return myBody;
    }

    @Override
    public String getBodyAsString() {
      throw new UnsupportedOperationException();
    }

    @Override
    public String getBodyAsString(@Nullable final String defaultCharsetName) {
      throw new UnsupportedOperationException();
    }

    @Override
    public String getBodyAsStringLimit(final int limit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int getStatusCode() {
      return myCanned.myStatus;
    }

    @NotNull
    @Override
    public String getStatusText() {
      return myCanned.myStatusText;
    }

    @Nullable
    @Override
    public String getHeader(@NotNull final String headerName) {
      if ("Content-Type".equalsIgnoreCase(headerName)) {
        return myCanned.myContentType;
      }
      if (AwsCredentialsRefreshParams.REFRESH_STATUS_HEADER.equalsIgnoreCase(headerName)) {
        return myCanned.myRefreshStatus;
      }
      return null;
    }

    @Override
    public void close() {
      myClosed = true;
    }
  }

  /**
   * The answer of the server that a {@link StubbedResponse} gives.
   */
  private static final class CannedResponse {
    private final int myStatus;
    @NotNull
    private final String myStatusText;
    @NotNull
    private final String myContentType;
    /**
     * The value of the {@link AwsCredentialsRefreshParams#REFRESH_STATUS_HEADER} response header.
     */
    @Nullable
    private final String myRefreshStatus;
    @NotNull
    private final String myBody;

    private CannedResponse(final int status, @NotNull final String statusText, @NotNull final String contentType, @Nullable final String refreshStatus,
                           @NotNull final String body) {
      myStatus = status;
      myStatusText = statusText;
      myContentType = contentType;
      myRefreshStatus = refreshStatus;
      myBody = body;
    }
  }

  @NotNull
  private static InputStream body(@NotNull String content) {
    return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
  }

  @NotNull
  private static String repeat(char c, int count) {
    StringBuilder result = new StringBuilder(count);
    for (int i = 0; i < count; i++) {
      result.append(c);
    }
    return result.toString();
  }
}
