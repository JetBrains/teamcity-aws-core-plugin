package jetbrains.buildServer.clouds.amazon.connector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.agent.AgentRunningBuild;
import jetbrains.buildServer.agent.BuildAgentConfiguration;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams;
import jetbrains.buildServer.util.ssl.SSLTrustStoreProvider;
import jetbrains.buildServer.xmlrpc.NodeIdHolder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mockito.Mockito;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.assertj.core.api.BDDAssertions.then;

/**
 * Refreshes through the authenticating proxy of the agent's configuration with the real request handler of
 * {@code HTTPRequestBuilder}. The server URL names a host that does not resolve, so a request that bypassed the proxy
 * would fail.
 */
public class HttpAwsCredentialsRefreshClientProxyTest extends BaseTestCase {
  private static final String SERVER_HOST = "teamcity.invalid";
  private static final String REFRESH_PATH = "/httpAuth" + AwsCredentialsRefreshParams.REFRESH_CONTROLLER_PATH;
  private static final String ENCODED_CREDENTIALS = "ZW5jb2RlZA==";
  private static final String BUILD_AUTHORIZATION = "Basic " + base64("TeamCityBuildId=42:accessCode");
  private static final String PROXY_LOGIN = "proxyUser";
  private static final String PROXY_PASSWORD = "proxyPassword";
  private static final String PROXY_AUTHORIZATION = "Basic " + base64(PROXY_LOGIN + ":" + PROXY_PASSWORD);

  private Map<String, String> myConfigurationParameters;
  private BuildAgentConfiguration myConfiguration;
  private AgentRunningBuild myBuild;
  @Nullable
  private TestProxy myProxy;

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    // TestNG runs every test method on the same instance.
    myProxy = null;
    myConfigurationParameters = new HashMap<>();
    myConfiguration = Mockito.mock(BuildAgentConfiguration.class);
    Mockito.when(myConfiguration.getConfigurationParameters()).thenReturn(myConfigurationParameters);
    Mockito.when(myConfiguration.getServerConnectionTimeout()).thenReturn(10);

    NodeIdHolder nodeIdHolder = Mockito.mock(NodeIdHolder.class, Mockito.CALLS_REAL_METHODS);
    Mockito.when(nodeIdHolder.getOwnerNodeId()).thenReturn("node-2");
    Mockito.when(nodeIdHolder.getExpirationTime()).thenReturn(60);
    myBuild = Mockito.mock(AgentRunningBuild.class);
    Mockito.when(myBuild.getAgentConfiguration()).thenReturn(myConfiguration);
    Mockito.when(myBuild.getAccessUser()).thenReturn("TeamCityBuildId=42");
    Mockito.when(myBuild.getAccessCode()).thenReturn("accessCode");
    Mockito.when(myBuild.getNodeIdHolder()).thenReturn(nodeIdHolder);
  }

  @AfterMethod(alwaysRun = true)
  @Override
  protected void tearDown() throws Exception {
    if (myProxy != null) {
      myProxy.close();
    }
    super.tearDown();
  }

  @Test
  public void refresh_goes_through_the_authenticating_proxy_of_the_agent_configuration() throws Exception {
    myProxy = new TestProxy();
    configureProxy(myProxy);
    Mockito.when(myConfiguration.getServerUrl()).thenReturn("http://" + SERVER_HOST + ":8111");

    then(client().requestEncodedCredentials(myBuild)).isEqualTo(ENCODED_CREDENTIALS);

    then(myProxy.myRequests).extracting(r -> r.myRequestLine)
                            .containsExactly("POST http://" + SERVER_HOST + ":8111" + REFRESH_PATH + " HTTP/1.1",
                                             "POST http://" + SERVER_HOST + ":8111" + REFRESH_PATH + " HTTP/1.1");
    ReceivedRequest authenticated = last(myProxy.myRequests);
    then(authenticated.header("Proxy-Authorization")).isEqualTo(PROXY_AUTHORIZATION);
    then(authenticated.header("Authorization")).isEqualTo(BUILD_AUTHORIZATION);
    then(authenticated.header("Cookie")).contains("node-2");
  }

  @NotNull
  private static HttpAwsCredentialsRefreshClient client() throws Exception {
    KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
    trustStore.load(null, null);
    SSLTrustStoreProvider trustStoreProvider = Mockito.mock(SSLTrustStoreProvider.class);
    Mockito.when(trustStoreProvider.getTrustStore()).thenReturn(trustStore);
    return new HttpAwsCredentialsRefreshClient(trustStoreProvider);
  }

  private void configureProxy(@NotNull final TestProxy proxy) {
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_HOST, InetAddress.getLoopbackAddress().getHostAddress());
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_PORT, String.valueOf(proxy.getPort()));
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_LOGIN, PROXY_LOGIN);
    myConfigurationParameters.put(HttpAwsCredentialsRefreshClient.SERVER_PROXY_PASSWORD, PROXY_PASSWORD);
  }

  /**
   * An HTTP proxy that asks for Basic credentials with a 407 and records each request head. With credentials, it
   * answers the request itself with {@link #ENCODED_CREDENTIALS}.
   */
  private static final class TestProxy implements AutoCloseable {
    private final ServerSocket myServerSocket;
    private final Queue<ReceivedRequest> myRequests = new ConcurrentLinkedQueue<>();
    private final List<Socket> mySockets = new ArrayList<>();

    private TestProxy() throws IOException {
      myServerSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      daemon(() -> {
        while (!myServerSocket.isClosed()) {
          try {
            Socket socket = track(myServerSocket.accept());
            daemon(() -> serve(socket));
          } catch (IOException e) {
            return;
          }
        }
      });
    }

    private int getPort() {
      return myServerSocket.getLocalPort();
    }

    private void serve(@NotNull final Socket client) {
      try {
        InputStream input = client.getInputStream();
        OutputStream output = client.getOutputStream();
        ReceivedRequest request;
        while ((request = ReceivedRequest.read(input)) != null) {
          myRequests.add(request);
          if (!PROXY_AUTHORIZATION.equals(request.header("Proxy-Authorization"))) {
            output.write(("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"test\"\r\n" +
                          "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
            continue;
          }
          output.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + ENCODED_CREDENTIALS.length() + "\r\nConnection: close\r\n\r\n" +
                        ENCODED_CREDENTIALS).getBytes(StandardCharsets.US_ASCII));
          output.flush();
          client.close();
          return;
        }
      } catch (IOException ignored) {
        // The client went away.
      }
    }

    @NotNull
    private synchronized Socket track(@NotNull final Socket socket) {
      mySockets.add(socket);
      return socket;
    }

    @Override
    public synchronized void close() throws IOException {
      myServerSocket.close();
      for (Socket socket : mySockets) {
        socket.close();
      }
    }

    private static void daemon(@NotNull final Runnable runnable) {
      Thread thread = new Thread(runnable, "test-proxy");
      thread.setDaemon(true);
      thread.start();
    }
  }

  /**
   * The request line and headers of a request, with header names in lower case.
   */
  private static final class ReceivedRequest {
    @NotNull
    private final String myRequestLine;
    @NotNull
    private final Map<String, String> myHeaders;

    private ReceivedRequest(@NotNull final String requestLine, @NotNull final Map<String, String> headers) {
      myRequestLine = requestLine;
      myHeaders = headers;
    }

    @Nullable
    private String header(@NotNull final String name) {
      return myHeaders.get(name.toLowerCase());
    }

    /**
     * Reads a request head, and skips the body its {@code Content-Length} announces.
     *
     * @return null at the end of the stream
     */
    @Nullable
    private static ReceivedRequest read(@NotNull final InputStream input) throws IOException {
      String requestLine = readLine(input);
      if (requestLine == null) {
        return null;
      }
      Map<String, String> headers = new HashMap<>();
      String line;
      while ((line = readLine(input)) != null && !line.isEmpty()) {
        int colon = line.indexOf(':');
        if (colon > 0) {
          headers.put(line.substring(0, colon).trim().toLowerCase(), line.substring(colon + 1).trim());
        }
      }
      String contentLength = headers.get("content-length");
      for (long remaining = contentLength == null ? 0 : Long.parseLong(contentLength); remaining > 0; remaining--) {
        if (input.read() == -1) {
          break;
        }
      }
      return new ReceivedRequest(requestLine, headers);
    }

    @Nullable
    private static String readLine(@NotNull final InputStream input) throws IOException {
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      int c;
      while ((c = input.read()) != -1) {
        if (c == '\n') {
          String text = line.toString(StandardCharsets.US_ASCII.name());
          return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
        }
        line.write(c);
      }
      return line.size() == 0 ? null : line.toString(StandardCharsets.US_ASCII.name());
    }
  }

  @NotNull
  private static ReceivedRequest last(@NotNull final Queue<ReceivedRequest> requests) {
    ReceivedRequest last = null;
    for (ReceivedRequest request : requests) {
      last = request;
    }
    then(last).isNotNull();
    return last;
  }

  @NotNull
  private static String base64(@NotNull final String text) {
    return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }
}
