package jetbrains.buildServer.clouds.amazon.connector;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import jetbrains.buildServer.agent.AgentRunningBuild;
import jetbrains.buildServer.agent.BuildAgentConfiguration;
import jetbrains.buildServer.xmlrpc.NodeIdHolder;
import org.jetbrains.annotations.NotNull;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.testng.Assert.*;

public class HttpAwsCredentialsRefreshClientTest {
  private HttpServer myServer;
  private AgentRunningBuild myBuild;
  private final AtomicReference<String> myMethod = new AtomicReference<>();
  private final AtomicReference<String> myPath = new AtomicReference<>();
  private final AtomicReference<String> myAuthorization = new AtomicReference<>();
  private volatile int myStatus;
  private volatile String myBody;

  @BeforeMethod
  public void setUp() throws IOException {
    myStatus = 200;
    myBody = "ZW5jb2RlZA==";
    myServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    myServer.createContext("/", exchange -> {
      myMethod.set(exchange.getRequestMethod());
      myPath.set(exchange.getRequestURI().getPath());
      myAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      byte[] body = myBody.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(myStatus, body.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(body);
      }
    });
    myServer.start();

    BuildAgentConfiguration configuration = mock(BuildAgentConfiguration.class);
    when(configuration.getServerUrl()).thenReturn("http://127.0.0.1:" + myServer.getAddress().getPort() + "/");
    when(configuration.getServerConnectionTimeout()).thenReturn(10);

    myBuild = mock(AgentRunningBuild.class);
    when(myBuild.getAgentConfiguration()).thenReturn(configuration);
    when(myBuild.getAccessUser()).thenReturn("TeamCityBuildId=42");
    when(myBuild.getAccessCode()).thenReturn("accessCode");
    when(myBuild.getNodeIdHolder()).thenReturn(mock(NodeIdHolder.class));
  }

  @AfterMethod
  public void tearDown() {
    myServer.stop(0);
  }

  @Test
  public void posts_with_build_credentials_and_returns_body() throws IOException {
    String result = new HttpAwsCredentialsRefreshClient().requestEncodedCredentials(myBuild);

    assertEquals(result, "ZW5jb2RlZA==");
    assertEquals(myMethod.get(), "POST");
    assertEquals(myPath.get(), "/httpAuth" + AwsCredentialsRefreshParams.REFRESH_CONTROLLER_PATH);
    assertEquals(myAuthorization.get(), HttpAwsCredentialsRefreshClient.basicAuthorization("TeamCityBuildId=42", "accessCode"));
  }

  @Test
  public void error_status_throws_without_the_body() {
    myStatus = 403;
    myBody = "secret error page";

    IOException e = expectThrows(IOException.class, () -> new HttpAwsCredentialsRefreshClient().requestEncodedCredentials(myBuild));

    assertTrue(e.getMessage().contains("HTTP 403"), e.getMessage());
    assertFalse(e.getMessage().contains("secret error page"), e.getMessage());
  }

  @Test
  public void empty_body_throws() {
    myBody = "  ";

    expectThrows(IOException.class, () -> new HttpAwsCredentialsRefreshClient().requestEncodedCredentials(myBuild));
  }

  @Test
  public void refresh_url_handles_trailing_slash() {
    assertEquals(HttpAwsCredentialsRefreshClient.refreshUrl("http://tc:8111"), "http://tc:8111/httpAuth/awsCredentials/refreshBuildCredentials.html");
    assertEquals(HttpAwsCredentialsRefreshClient.refreshUrl("http://tc:8111/"), "http://tc:8111/httpAuth/awsCredentials/refreshBuildCredentials.html");
    assertEquals(HttpAwsCredentialsRefreshClient.refreshUrl("https://tc.example/ctx"), "https://tc.example/ctx/httpAuth/awsCredentials/refreshBuildCredentials.html");
  }

  @Test
  public void basic_authorization_encodes_user_and_password() {
    assertEquals(HttpAwsCredentialsRefreshClient.basicAuthorization("user", "pass"), "Basic dXNlcjpwYXNz");
  }

  @NotNull
  private static <T extends Throwable> T expectThrows(@NotNull Class<T> type, @NotNull ThrowingRunnable runnable) {
    try {
      runnable.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
      fail("Unexpected exception " + t, t);
    }
    fail("Expected " + type.getName());
    return null;
  }

  private interface ThrowingRunnable {
    void run() throws Throwable;
  }
}
