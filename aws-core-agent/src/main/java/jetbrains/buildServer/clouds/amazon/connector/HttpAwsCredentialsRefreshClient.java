package jetbrains.buildServer.clouds.amazon.connector;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import jetbrains.buildServer.agent.AgentRunningBuild;
import jetbrains.buildServer.http.HttpUserAgent;
import jetbrains.buildServer.xmlrpc.NodeIdCookie;
import jetbrains.buildServer.xmlrpc.NodeIdHolder;
import org.apache.commons.httpclient.Cookie;
import org.jetbrains.annotations.NotNull;

/**
 * Posts to the refresh endpoint of the server under {@code /httpAuth}, authenticated as the running build with
 * {@link AgentRunningBuild#getAccessUser()} and {@link AgentRunningBuild#getAccessCode()}, the way the S3 artifact
 * storage agent asks the server for pre-signed URLs. On a multi-node server, the node-id cookie of the build routes
 * the request to the node that runs the build.
 */
public class HttpAwsCredentialsRefreshClient implements AwsCredentialsRefreshClient {
  @NotNull
  @Override
  public String requestEncodedCredentials(@NotNull final AgentRunningBuild build) throws IOException {
    URL url = new URL(refreshUrl(build.getAgentConfiguration().getServerUrl()));
    int timeoutMillis = (int)TimeUnit.SECONDS.toMillis(build.getAgentConfiguration().getServerConnectionTimeout());

    HttpURLConnection connection = (HttpURLConnection)url.openConnection();
    try {
      connection.setRequestMethod("POST");
      connection.setConnectTimeout(timeoutMillis);
      connection.setReadTimeout(timeoutMillis);
      connection.setUseCaches(false);
      connection.setInstanceFollowRedirects(true);
      connection.setRequestProperty("Authorization", basicAuthorization(build.getAccessUser(), build.getAccessCode()));
      connection.setRequestProperty("User-Agent", HttpUserAgent.getUserAgent());
      connection.setRequestProperty("Accept", "text/plain");
      setNodeIdCookie(connection, build.getNodeIdHolder(), url);
      connection.setDoOutput(true);
      connection.getOutputStream().close();

      int status = connection.getResponseCode();
      if (status != HttpURLConnection.HTTP_OK) {
        // The error body is the server's error page: report the status line only.
        throw new IOException("The server answered the AWS credentials refresh request with HTTP " + status + " " + connection.getResponseMessage());
      }
      try (InputStream body = connection.getInputStream()) {
        String encodedCredentials = new String(readAll(body), StandardCharsets.UTF_8).trim();
        if (encodedCredentials.isEmpty()) {
          throw new IOException("The server answered the AWS credentials refresh request with an empty body");
        }
        return encodedCredentials;
      }
    } finally {
      connection.disconnect();
    }
  }

  @NotNull
  private static byte[] readAll(@NotNull final InputStream input) throws IOException {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int read;
    while ((read = input.read(buffer)) != -1) {
      output.write(buffer, 0, read);
    }
    return output.toByteArray();
  }

  @NotNull
  static String refreshUrl(@NotNull final String serverUrl) {
    String base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
    return base + "/httpAuth" + AwsCredentialsRefreshParams.REFRESH_CONTROLLER_PATH;
  }

  @NotNull
  static String basicAuthorization(@NotNull final String user, @NotNull final String password) {
    byte[] userAndPassword = (user + ":" + password).getBytes(StandardCharsets.UTF_8);
    return "Basic " + Base64.getEncoder().encodeToString(userAndPassword);
  }

  private static void setNodeIdCookie(@NotNull final HttpURLConnection connection, @NotNull final NodeIdHolder nodeIdHolder, @NotNull final URL url) {
    if (nodeIdHolder.getOwnerNodeId() == null) {
      return;
    }
    Cookie cookie = NodeIdCookie.getCookie(nodeIdHolder, url);
    if (cookie != null) {
      connection.setRequestProperty("Cookie", cookie.getName() + "=" + cookie.getValue());
    }
  }
}
