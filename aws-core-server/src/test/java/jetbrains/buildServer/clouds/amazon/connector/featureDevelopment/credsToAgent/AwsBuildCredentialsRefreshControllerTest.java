package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import jetbrains.buildServer.BuildAuthUtil;
import jetbrains.buildServer.serverSide.RunningBuildsManager;
import jetbrains.buildServer.serverSide.SRunningBuild;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.web.openapi.WebControllerManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsRefreshParams.REFRESH_BEFORE_EACH_STEP_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsRefreshParams.REFRESH_CONTROLLER_PATH;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;

public class AwsBuildCredentialsRefreshControllerTest {
  private static final long BUILD_ID = 42;
  private static final String ACCESS_CODE = "access-code";
  private static final String ENCODED_CREDENTIALS = "W2RlZmF1bHRdCmF3c19zZWNyZXRfYWNjZXNzX2tleT1TRUNSRVQK";

  private RunningBuildsManager myRunningBuildsManager;
  private BuildAwsCredentialsProvider myCredentialsProvider;
  private WebControllerManager myWebControllerManager;
  private AwsBuildCredentialsRefreshController myController;
  private SRunningBuild myBuild;
  private HttpServletRequest myRequest;
  private HttpServletResponse myResponse;
  private StringWriter myBody;

  @BeforeMethod
  public void setUp() throws Exception {
    myRunningBuildsManager = mock(RunningBuildsManager.class);
    myCredentialsProvider = mock(BuildAwsCredentialsProvider.class);
    myWebControllerManager = mock(WebControllerManager.class);
    myController = new AwsBuildCredentialsRefreshController(myWebControllerManager, myRunningBuildsManager, myCredentialsProvider);

    myBuild = mock(SRunningBuild.class, RETURNS_DEEP_STUBS);
    when(myBuild.getBuildId()).thenReturn(BUILD_ID);
    when(myBuild.getAgentAccessCode()).thenReturn(ACCESS_CODE);
    when(myBuild.getParametersProvider().get(REFRESH_BEFORE_EACH_STEP_PARAM)).thenReturn("true");
    when(myRunningBuildsManager.findRunningBuildById(BUILD_ID)).thenReturn(myBuild);
    when(myCredentialsProvider.getEncodedCredentials(myBuild)).thenReturn(ENCODED_CREDENTIALS);

    myRequest = mock(HttpServletRequest.class);
    when(myRequest.getMethod()).thenReturn("POST");
    givenAuthorization(BuildAuthUtil.makeUserId(BUILD_ID), ACCESS_CODE);

    myResponse = mock(HttpServletResponse.class);
    myBody = new StringWriter();
    when(myResponse.getWriter()).thenReturn(new PrintWriter(myBody));
  }

  @Test
  public void registers_the_refresh_path() {
    verify(myWebControllerManager).registerController(REFRESH_CONTROLLER_PATH, myController);
  }

  @Test
  public void success_returns_the_encoded_credentials() throws Exception {
    myController.doHandle(myRequest, myResponse);

    verify(myResponse).setStatus(HttpServletResponse.SC_OK);
    verify(myResponse, never()).sendError(anyInt(), anyString());
    assertEquals(myBody.toString(), ENCODED_CREDENTIALS);
  }

  @Test
  public void get_is_not_allowed() throws Exception {
    when(myRequest.getMethod()).thenReturn("GET");

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_METHOD_NOT_ALLOWED), anyString());
    verifyNoCredentialsRequested();
  }

  @Test
  public void no_authorization_header_is_unauthorized() throws Exception {
    givenAuthorization(null, null);

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_UNAUTHORIZED), anyString());
    verifyNoCredentialsRequested();
  }

  @Test
  public void user_credentials_instead_of_build_credentials_are_a_bad_request() throws Exception {
    givenAuthorization("admin", "password");

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_BAD_REQUEST), anyString());
    verifyNoCredentialsRequested();
  }

  @Test
  public void build_that_is_not_running_is_a_bad_request() throws Exception {
    givenAuthorization(BuildAuthUtil.makeUserId(7), ACCESS_CODE);

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_BAD_REQUEST), anyString());
    verifyNoCredentialsRequested();
  }

  @Test
  public void wrong_access_code_is_unauthorized() throws Exception {
    givenAuthorization(BuildAuthUtil.makeUserId(BUILD_ID), "wrong");

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_UNAUTHORIZED), anyString());
    verifyNoCredentialsRequested();
  }

  @Test
  public void build_without_the_parameter_is_forbidden() throws Exception {
    when(myBuild.getParametersProvider().get(REFRESH_BEFORE_EACH_STEP_PARAM)).thenReturn(null);

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_FORBIDDEN), contains(REFRESH_BEFORE_EACH_STEP_PARAM));
    verifyNoCredentialsRequested();
  }

  @Test
  public void build_with_the_parameter_false_is_forbidden() throws Exception {
    when(myBuild.getParametersProvider().get(REFRESH_BEFORE_EACH_STEP_PARAM)).thenReturn("false");

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_FORBIDDEN), anyString());
    verifyNoCredentialsRequested();
  }

  @Test
  public void build_without_aws_credentials_feature_is_not_found() throws Exception {
    when(myCredentialsProvider.getEncodedCredentials(myBuild)).thenReturn(null);

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_NOT_FOUND), anyString());
  }

  @Test
  public void credentials_failure_is_a_bad_gateway_with_the_reason() throws Exception {
    when(myCredentialsProvider.getEncodedCredentials(myBuild)).thenThrow(new ConnectionCredentialsException("STS said no"));

    myController.doHandle(myRequest, myResponse);

    verify(myResponse).sendError(eq(HttpServletResponse.SC_BAD_GATEWAY), contains("STS said no"));
  }

  @Test
  public void error_responses_carry_no_credentials() throws Exception {
    when(myBuild.getParametersProvider().get(REFRESH_BEFORE_EACH_STEP_PARAM)).thenReturn("false");

    myController.doHandle(myRequest, myResponse);

    assertFalse(myBody.toString().contains(ENCODED_CREDENTIALS));
  }

  private void verifyNoCredentialsRequested() throws ConnectionCredentialsException {
    verify(myCredentialsProvider, never()).getEncodedCredentials(any());
  }

  private void givenAuthorization(@Nullable String user, @Nullable String password) {
    when(myRequest.getHeader("Authorization")).thenReturn(user == null ? null : basic(user, password));
  }

  @NotNull
  private static String basic(@NotNull String user, @Nullable String password) {
    return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
  }
}
