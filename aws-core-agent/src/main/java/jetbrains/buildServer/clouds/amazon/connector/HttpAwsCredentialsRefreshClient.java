package jetbrains.buildServer.clouds.amazon.connector;

import com.google.common.annotations.VisibleForTesting;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import jetbrains.buildServer.agent.AgentRunningBuild;
import jetbrains.buildServer.agent.BuildAgentConfiguration;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams;
import jetbrains.buildServer.http.SimpleCredentials;
import jetbrains.buildServer.util.HTTPRequestBuilder;
import jetbrains.buildServer.util.StringUtil;
import jetbrains.buildServer.util.http.HttpMethod;
import jetbrains.buildServer.util.ssl.SSLTrustStoreProvider;
import jetbrains.buildServer.xmlrpc.NodeIdCookie;
import jetbrains.buildServer.xmlrpc.NodeIdHolder;
import org.apache.commons.httpclient.Cookie;
import org.apache.http.client.utils.URIBuilder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Posts to the refresh endpoint of the server under {@code /httpAuth}, authenticated as the running build with
 * {@link AgentRunningBuild#getAccessUser()} and {@link AgentRunningBuild#getAccessCode()}. The request goes through the
 * agent's server proxy and trusts the agent's trusted certificates, like the agent's own requests to the server. On a
 * multi-node server, the node-id cookie of the build routes the request to the node that runs the build.
 */
public class HttpAwsCredentialsRefreshClient implements AwsCredentialsRefreshClient {
  /**
   * Bounds the memory a misrouted response can take. A profile with a session token takes about 2 KB, so the limit is
   * far above any credentials set the server sends.
   */
  static final int MAX_CREDENTIALS_BYTES = 4 * 1024 * 1024;
  static final int MAX_ERROR_BODY_BYTES = 8 * 1024;
  static final int MAX_ERROR_REASON_CHARS = 500;

  static final String SERVER_PROXY_HOST = "teamcity.http.proxyHost";
  static final String SERVER_PROXY_PORT = "teamcity.http.proxyPort";
  static final String SERVER_PROXY_LOGIN = "teamcity.http.proxyLogin";
  static final String SERVER_PROXY_PASSWORD = "teamcity.http.proxyPassword";

  @NotNull
  private final SSLTrustStoreProvider myTrustStoreProvider;
  @NotNull
  private final HTTPRequestBuilder.RequestHandler myRequestHandler;

  public HttpAwsCredentialsRefreshClient(@NotNull final SSLTrustStoreProvider trustStoreProvider) {
    this(trustStoreProvider, new HTTPRequestBuilder.DelegatingRequestHandler());
  }

  @VisibleForTesting
  HttpAwsCredentialsRefreshClient(@NotNull final SSLTrustStoreProvider trustStoreProvider, @NotNull final HTTPRequestBuilder.RequestHandler requestHandler) {
    myTrustStoreProvider = trustStoreProvider;
    myRequestHandler = requestHandler;
  }

  @NotNull
  @Override
  public String requestEncodedCredentials(@NotNull final AgentRunningBuild build) throws IOException {
    HTTPRequestBuilder.Request request = createRequest(build);
    try (HTTPRequestBuilder.Response response = myRequestHandler.doSyncRequest(request)) {
      // Closing the response drops the connection instead of reading the rest of a body that readResponse left unread.
      return readResponse(new RefreshResponse(response.getStatusCode(), response.getStatusText(), response.getHeader("Content-Type"),
                                              response.getHeader(AwsCredentialsRefreshParams.REFRESH_STATUS_HEADER), response.getContentStream()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while requesting refreshed AWS credentials");
    } catch (IOException | RuntimeException e) {
      throw e;
    } catch (Exception e) {
      // A URISyntaxException of the request, or an exception of Response.close(), which declares Exception.
      throw new IOException("The AWS credentials refresh request failed: " + e.getMessage(), e);
    }
  }

  /**
   * Configures the request the way the HashiCorp Vault agent plugin configures its request to the server.
   * {@link HTTPRequestBuilder} sets up the TLS socket factory with the agent's trusted certificates and a hostname
   * verifier, so the build access code reaches only the configured server.
   */
  @NotNull
  HTTPRequestBuilder.Request createRequest(@NotNull final AgentRunningBuild build) throws IOException {
    BuildAgentConfiguration configuration = build.getAgentConfiguration();
    String url = refreshUrl(configuration.getServerUrl());
    try {
      HTTPRequestBuilder builder = new HTTPRequestBuilder(url)
        .withMethod(HttpMethod.POST)
        .withCredentials(new SimpleCredentials(build.getAccessUser(), build.getAccessCode()))
        .withHeader("Accept", "text/plain")
        .withTimeout(configuration.getServerConnectionTimeout() * 1000)
        .allowNonSecureConnection(true)
        .withPreemptiveAuthentication(true)
        .withTrustStore(myTrustStoreProvider.getTrustStore());
      applyServerProxy(builder, configuration);
      Cookie nodeIdCookie = nodeIdCookie(build.getNodeIdHolder(), new URI(url).toURL());
      if (nodeIdCookie != null) {
        builder.withCookie(nodeIdCookie);
      }
      return builder.build();
    } catch (URISyntaxException e) {
      throw new IOException("Invalid AWS credentials refresh request: " + e.getMessage(), e);
    }
  }

  /**
   * Applies the server proxy of {@code buildAgent.properties}. The agent reads the same properties for its own
   * requests to the server, but exposes them only on its internal configuration interface.
   */
  private static void applyServerProxy(@NotNull final HTTPRequestBuilder builder, @NotNull final BuildAgentConfiguration configuration) throws URISyntaxException {
    Map<String, String> parameters = configuration.getConfigurationParameters();
    String proxyHost = parameters.get(SERVER_PROXY_HOST);
    if (StringUtil.isEmpty(proxyHost)) {
      return;
    }
    builder.withProxyHost(new URIBuilder().setHost(proxyHost).setPort(StringUtil.parseInt(StringUtil.emptyIfNull(parameters.get(SERVER_PROXY_PORT)), -1)).build());
    String login = parameters.get(SERVER_PROXY_LOGIN);
    String password = parameters.get(SERVER_PROXY_PASSWORD);
    if (StringUtil.isNotEmpty(login) && StringUtil.isNotEmpty(password)) {
      builder.withProxyCredentials(new SimpleCredentials(login, password));
    }
  }

  /**
   * Returns the Base64 encoded credentials of a successful response. Otherwise throws with the status line and, for a
   * plain text body, the reason: the refresh controller and the server's authentication answer errors with a short
   * plain text message, such as the reason STS refused the session. Any other body, such as the HTML error page of a
   * proxy, stays out of the message. Both bodies are read up to a limit.
   *
   * @throws AwsCredentialsRefreshClient.NoCredentialsToRefreshException for a 403 or 404 with that header set to
   *                                                                     {@link AwsCredentialsRefreshParams#REFRESH_UNAVAILABLE}
   */
  @NotNull
  static String readResponse(@NotNull final RefreshResponse response) throws IOException {
    int status = response.myStatus;
    String refreshStatus = response.myRefreshStatus;
    InputStream body = response.myBody;
    if (status != 200) {
      // The server decides at build start whether the build gets refreshed credentials, so its own refusal does not
      // change. A 403 or 404 without the header, such as the error page of a reverse proxy, may.
      boolean refusedForTheBuild = (status == 404 || status == 403) &&
                                   refreshStatus != null && AwsCredentialsRefreshParams.REFRESH_UNAVAILABLE.equalsIgnoreCase(refreshStatus.trim());
      String reason = body != null && isPlainText(response.myContentType) ? errorReason(new String(readUpTo(body, MAX_ERROR_BODY_BYTES), StandardCharsets.UTF_8)) : "";
      String message = "The server answered the AWS credentials refresh request with HTTP " + status + " " + response.myStatusText + (reason.isEmpty() ? "" : ": " + reason);
      throw refusedForTheBuild ? new AwsCredentialsRefreshClient.NoCredentialsToRefreshException(message) : new IOException(message);
    }

    byte[] content = body == null ? new byte[0] : readUpTo(body, MAX_CREDENTIALS_BYTES + 1);
    if (content.length > MAX_CREDENTIALS_BYTES) {
      throw new IOException("The server answered the AWS credentials refresh request with more than " + MAX_CREDENTIALS_BYTES + " bytes");
    }
    String encodedCredentials = new String(content, StandardCharsets.UTF_8).trim();
    if (encodedCredentials.isEmpty()) {
      throw new IOException("The server answered the AWS credentials refresh request with an empty body");
    }
    return encodedCredentials;
  }

  static final class RefreshResponse {
    private final int myStatus;
    @Nullable
    private final String myStatusText;
    @Nullable
    private final String myContentType;
    /**
     * The value of the {@link AwsCredentialsRefreshParams#REFRESH_STATUS_HEADER} response header.
     */
    @Nullable
    private final String myRefreshStatus;
    @Nullable
    private final InputStream myBody;

    RefreshResponse(final int status, @Nullable final String statusText, @Nullable final String contentType, @Nullable final String refreshStatus,
                    @Nullable final InputStream body) {
      myStatus = status;
      myStatusText = statusText;
      myContentType = contentType;
      myRefreshStatus = refreshStatus;
      myBody = body;
    }
  }

  @NotNull
  static String errorReason(@NotNull final String body) {
    String reason = body.replaceAll("\\s+", " ").trim();
    return reason.length() > MAX_ERROR_REASON_CHARS ? reason.substring(0, MAX_ERROR_REASON_CHARS) + "..." : reason;
  }

  private static boolean isPlainText(@Nullable final String contentType) {
    return contentType != null && contentType.toLowerCase().startsWith("text/plain");
  }

  @NotNull
  private static byte[] readUpTo(@NotNull final InputStream input, final int limitBytes) throws IOException {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int readBytes;
    while (output.size() < limitBytes && (readBytes = input.read(buffer, 0, Math.min(buffer.length, limitBytes - output.size()))) != -1) {
      output.write(buffer, 0, readBytes);
    }
    return output.toByteArray();
  }

  @NotNull
  static String refreshUrl(@NotNull final String serverUrl) {
    String base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
    return base + "/httpAuth" + AwsCredentialsRefreshParams.REFRESH_CONTROLLER_PATH;
  }

  @Nullable
  private static Cookie nodeIdCookie(@NotNull final NodeIdHolder nodeIdHolder, @NotNull final URL url) {
    return nodeIdHolder.getOwnerNodeId() == null ? null : NodeIdCookie.getCookie(nodeIdHolder, url);
  }
}
