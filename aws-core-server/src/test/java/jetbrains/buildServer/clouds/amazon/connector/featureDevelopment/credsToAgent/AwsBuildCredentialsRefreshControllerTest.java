package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.clouds.amazon.connector.LinkedAwsConnectionProvider;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.*;
import jetbrains.buildServer.serverSide.connections.ProjectConnectionsManager;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.serverSide.connections.credentials.ProjectConnectionCredentialsManager;
import jetbrains.buildServer.serverSide.impl.ProjectEx;
import jetbrains.buildServer.util.EventDispatcher;
import jetbrains.buildServer.web.openapi.WebControllerManager;
import jetbrains.buildServer.web.util.WebAuthUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import software.amazon.awssdk.core.exception.SdkClientException;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.*;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsTestUtils.*;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsSessionCredentialsParams.SESSION_DURATION_PARAM;
import static org.assertj.core.api.BDDAssertions.then;

public class AwsBuildCredentialsRefreshControllerTest extends BaseTestCase {
  private static final long BUILD_ID = 42;
  private static final String SECRET_AFTER_BLOCKED = "SECRET_AFTER_BLOCKED";

  private RunningBuildsManager myRunningBuildsManager;
  private LinkedAwsConnectionProvider myLinkedAwsConnectionProvider;
  private ProjectConnectionsManager myConnectionsManager;
  private ProjectConnectionCredentialsManager myCredentialsManager;
  private WebControllerManager myWebControllerManager;
  private BuildServerListener myBuildServerListener;
  private AwsBuildCredentialsRefreshController myController;
  private RunningBuildEx myBuild;
  private Map<String, String> myConfiguredParameters;
  private Map<String, String> myTemporaryStorage;
  private List<SBuildFeatureDescriptor> myFeatures;
  private HttpServletRequest myRequest;
  private HttpServletResponse myResponse;
  private StringWriter myBody;

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    myRunningBuildsManager = Mockito.mock(RunningBuildsManager.class);
    myLinkedAwsConnectionProvider = Mockito.mock(LinkedAwsConnectionProvider.class);
    myConnectionsManager = Mockito.mock(ProjectConnectionsManager.class);
    myCredentialsManager = Mockito.mock(ProjectConnectionCredentialsManager.class);
    myWebControllerManager = Mockito.mock(WebControllerManager.class);
    givenController();

    myBuild = Mockito.mock(RunningBuildEx.class, Mockito.RETURNS_DEEP_STUBS);
    Mockito.when(myBuild.getBuildId()).thenReturn(BUILD_ID);
    myTemporaryStorage = givenTemporaryCustomDataStorage(myBuild);
    myConfiguredParameters = new HashMap<>();
    givenConfiguredParameters(myBuild, myConfiguredParameters);
    BuildTypeEx buildType = Mockito.mock(BuildTypeEx.class);
    ProjectEx project = Mockito.mock(ProjectEx.class);
    Mockito.when(project.getProjectId()).thenReturn(PROJECT_ID);
    Mockito.when(buildType.getProject()).thenReturn(project);
    Mockito.when(myBuild.getBuildType()).thenReturn(buildType);
    myFeatures = new ArrayList<>();
    Mockito.when(myBuild.getBuildFeaturesOfType(AwsConnBuildFeatureParams.AWS_CONN_TO_ENV_VARS_BUILD_FEATURE_TYPE)).thenReturn(myFeatures);
    Mockito.when(myRunningBuildsManager.findRunningBuildById(BUILD_ID)).thenReturn(myBuild);

    givenConnection(myConnectionsManager, "CONN_A", Collections.emptyMap());
    givenCredentials("CONN_A", "SECRET_A");

    myRequest = Mockito.mock(HttpServletRequest.class);
    Mockito.when(myRequest.getMethod()).thenReturn("POST");
    givenAuthenticatedBuild(BUILD_ID);
    givenNewResponse();
  }

  @Test
  public void registers_the_refresh_path() {
    Mockito.verify(myWebControllerManager).registerController(REFRESH_CONTROLLER_PATH, myController);
  }

  @Test
  public void success_returns_the_credentials_of_the_granted_connections() throws Exception {
    givenConnection(myConnectionsManager, "CONN_B", Collections.emptyMap());
    givenCredentials("CONN_B", "SECRET_B");
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null), new GrantedAwsConnection("second", "CONN_B", null));

    myController.doHandle(myRequest, myResponse);

    Mockito.verify(myResponse).setStatus(HttpServletResponse.SC_OK);
    Mockito.verify(myResponse, Mockito.never()).setStatus(ArgumentMatchers.intThat(status -> status != HttpServletResponse.SC_OK));
    then(decode(myBody.toString())).contains("[default]\n", "aws_secret_access_key=SECRET_A\n", "[second]\n", "aws_secret_access_key=SECRET_B\n");
  }

  @Test
  public void refresh_uses_the_granted_connection_even_when_the_feature_now_names_another() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    // A running step changed the parameter that the feature's connection ID references.
    givenFeature("CONN_B");
    givenConnection(myConnectionsManager, "CONN_B", Collections.emptyMap());
    givenCredentials("CONN_B", "SECRET_B");

    myController.doHandle(myRequest, myResponse);

    Mockito.verify(myResponse).setStatus(HttpServletResponse.SC_OK);
    then(decode(myBody.toString())).contains("SECRET_A").doesNotContain("SECRET_B");
    Mockito.verify(myCredentialsManager, Mockito.never()).requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq("CONN_B"), ArgumentMatchers.any());
    Mockito.verifyNoInteractions(myLinkedAwsConnectionProvider);
  }

  @Test
  public void refresh_bypasses_the_cache_and_passes_the_granted_session_duration() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", "30"));

    myController.doHandle(myRequest, myResponse);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, String>> additionalProperties = ArgumentCaptor.forClass(Map.class);
    Mockito.verify(myCredentialsManager).requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq("CONN_A"), additionalProperties.capture());
    then(additionalProperties.getValue()).containsEntry(AwsConnBuildFeatureParams.DISABLE_CACHE_PROPERTY, "true")
                                         .containsEntry(SESSION_DURATION_PARAM, "30");
  }

  @Test
  public void get_is_not_allowed() throws Exception {
    Mockito.when(myRequest.getMethod()).thenReturn("GET");

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_METHOD_NOT_ALLOWED, "");
    verifyNoCredentialsRequested();
  }

  @Test
  public void request_without_an_authenticated_build_is_unauthorized() throws Exception {
    // The interceptors authenticate no build for a request without build credentials, with user credentials, or with
    // a wrong access code.
    givenAuthenticatedBuild(null);

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_UNAUTHORIZED, "");
    verifyNoCredentialsRequested();
  }

  @Test
  public void build_that_is_not_running_is_a_bad_request() throws Exception {
    givenAuthenticatedBuild(7L);

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_BAD_REQUEST, "");
    verifyNoCredentialsRequested();
  }

  @Test
  public void build_without_a_grant_is_not_found_for_the_rest_of_the_build() throws Exception {
    givenFeature("CONN_A");

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_NOT_FOUND, "no AWS credentials refresh grant");
    then(myBody.toString()).contains("AWS Credentials build feature", REFRESH_BEFORE_EACH_STEP_PARAM, "before the plugin recorded grants", "unreadable");
    Mockito.verify(myResponse).setHeader(REFRESH_STATUS_HEADER, REFRESH_UNAVAILABLE);
    verifyNoCredentialsRequested();
  }

  @Test
  public void build_that_started_with_the_parameter_false_has_no_grant_for_the_rest_of_the_build() throws Exception {
    givenGrant("false");

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_NOT_FOUND, REFRESH_BEFORE_EACH_STEP_PARAM + " was not true when the build started");
    Mockito.verify(myResponse).setHeader(REFRESH_STATUS_HEADER, REFRESH_UNAVAILABLE);
    verifyNoCredentialsRequested();
  }

  @Test
  public void parameter_that_the_running_build_sets_does_not_grant_the_refresh() throws Exception {
    // ##teamcity[setParameter] changes the build's parameters only.
    givenGrant("false");
    Mockito.when(myBuild.getParametersProvider().get(REFRESH_BEFORE_EACH_STEP_PARAM)).thenReturn("true");
    Mockito.when(myBuild.getParametersProvider().get(REFRESH_GRANTED_PARAM)).thenReturn("true");

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_NOT_FOUND, "no AWS credentials refresh grant");
    verifyNoCredentialsRequested();
  }

  @Test
  public void granted_connection_that_no_longer_exists_is_a_bad_gateway() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null), new GrantedAwsConnection("gone", "CONN_GONE", null));

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_BAD_GATEWAY, "CONN_GONE");
    Mockito.verify(myResponse, Mockito.never()).setHeader(ArgumentMatchers.eq(REFRESH_STATUS_HEADER), ArgumentMatchers.any());
    then(myBody.toString()).doesNotContain("SECRET_A");
  }

  @Test
  public void granted_connection_that_is_no_longer_available_for_builds_is_a_bad_gateway() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    givenConnection(myConnectionsManager, "CONN_A", Collections.singletonMap(AwsCloudConnectorConstants.ALLOWED_IN_BUILDS_PARAM, "false"));

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_BAD_GATEWAY, "CONN_A");
    verifyNoCredentialsRequested();
  }

  @Test
  public void credentials_failure_is_a_bad_gateway_with_the_reason() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    Mockito.when(myCredentialsManager.requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq("CONN_A"), ArgumentMatchers.any()))
           .thenThrow(new ConnectionCredentialsException("STS said no"));

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_BAD_GATEWAY, "STS said no");
  }

  @Test
  public void aws_sdk_failure_is_a_bad_gateway_with_the_reason() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    Mockito.when(myCredentialsManager.requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq("CONN_A"), ArgumentMatchers.any()))
           .thenThrow(SdkClientException.create("Rate exceeded"));

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_BAD_GATEWAY, "Rate exceeded");
  }

  @Test
  public void request_after_a_finished_refresh_gets_a_new_session() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    myController.doHandle(myRequest, myResponse);

    givenCredentials("CONN_A", "SECRET_NEW");
    givenNewResponse();
    myController.doHandle(myRequest, myResponse);

    Mockito.verify(myResponse).setStatus(HttpServletResponse.SC_OK);
    then(decode(myBody.toString())).contains("SECRET_NEW").doesNotContain("SECRET_A");
    verifyCredentialsRequests(2);
  }

  @Test
  public void request_after_a_failed_refresh_gets_a_new_session_instead_of_the_failure() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    Mockito.when(myCredentialsManager.requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq("CONN_A"), ArgumentMatchers.any()))
           .thenThrow(new ConnectionCredentialsException("STS said no"))
           .thenReturn(credentialsWithSecret("SECRET_RETRY"));
    myController.doHandle(myRequest, myResponse);
    verifyError(HttpServletResponse.SC_BAD_GATEWAY, "STS said no");

    givenNewResponse();
    myController.doHandle(myRequest, myResponse);

    Mockito.verify(myResponse).setStatus(HttpServletResponse.SC_OK);
    then(myBody.toString()).doesNotContain("STS said no");
    then(decode(myBody.toString())).contains("SECRET_RETRY");
    verifyCredentialsRequests(2);
  }

  @Test
  public void requests_during_a_refresh_of_the_build_are_unavailable_and_make_no_credentials_request() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    BlockedRequest first = startRequestBlockedInCredentialsRequest(() -> credentialsWithSecret("SECRET_ONCE"));

    for (int i = 0; i < 3; i++) {
      givenNewResponse();
      myController.doHandle(myRequest, myResponse);
      verifyError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "in progress");
      Mockito.verify(myResponse, Mockito.never()).setHeader(ArgumentMatchers.eq(REFRESH_STATUS_HEADER), ArgumentMatchers.any());
    }
    first.finish();

    verifyCredentialsRequests(1);
    Mockito.verify(first.myResponse).setStatus(HttpServletResponse.SC_OK);
    then(decode(first.myBody.toString())).contains("SECRET_ONCE");
  }

  @Test
  public void finished_build_drops_its_refresh_in_flight() throws Exception {
    verifyListenerDropsRefreshInFlight(() -> myBuildServerListener.buildFinished(myBuild));
  }

  @Test
  public void interrupted_build_drops_its_refresh_in_flight() throws Exception {
    verifyListenerDropsRefreshInFlight(() -> myBuildServerListener.buildInterrupted(myBuild));
  }

  @Test
  public void refresh_that_ends_after_its_build_ended_keeps_a_later_refresh_in_flight() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    BlockedRequest first = startRequestBlockedInCredentialsRequest(() -> credentialsWithSecret("SECRET_FIRST"));
    myBuildServerListener.buildFinished(myBuild);
    givenNewResponse();
    BlockedRequest second = startRequestBlockedInCredentialsRequest(() -> credentialsWithSecret("SECRET_SECOND"));
    first.finish();

    givenNewResponse();
    myController.doHandle(myRequest, myResponse);
    second.finish();

    verifyError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "in progress");
    Mockito.verify(first.myResponse).setStatus(HttpServletResponse.SC_OK);
    then(decode(first.myBody.toString())).contains("SECRET_FIRST");
    Mockito.verify(second.myResponse).setStatus(HttpServletResponse.SC_OK);
    then(decode(second.myBody.toString())).contains("SECRET_SECOND");
    verifyCredentialsRequests(2);
  }

  @Test
  public void error_responses_carry_no_credentials() throws Exception {
    givenGrant("false");

    myController.doHandle(myRequest, myResponse);

    then(myBody.toString()).doesNotContain("SECRET_A");
  }

  @Test
  public void unparsable_connection_count_is_no_grant() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    myTemporaryStorage.put(AwsCredentialsRefreshState.CONNECTION_COUNT_KEY, "one");

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_NOT_FOUND, "");
    Mockito.verify(myResponse).setHeader(REFRESH_STATUS_HEADER, REFRESH_UNAVAILABLE);
    verifyNoCredentialsRequested();
  }

  @Test
  public void missing_connection_id_below_the_count_is_no_grant() throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    myTemporaryStorage.put(AwsCredentialsRefreshState.CONNECTION_COUNT_KEY, "2");

    myController.doHandle(myRequest, myResponse);

    verifyError(HttpServletResponse.SC_NOT_FOUND, "");
    Mockito.verify(myResponse).setHeader(REFRESH_STATUS_HEADER, REFRESH_UNAVAILABLE);
    verifyNoCredentialsRequested();
  }

  private void givenController() {
    @SuppressWarnings("unchecked")
    EventDispatcher<BuildServerListener> eventDispatcher = Mockito.mock(EventDispatcher.class);
    myController = new AwsBuildCredentialsRefreshController(myWebControllerManager, myRunningBuildsManager,
                                                            new BuildAwsCredentialsProvider(myLinkedAwsConnectionProvider, myConnectionsManager, myCredentialsManager),
                                                            eventDispatcher);
    ArgumentCaptor<BuildServerListener> listener = ArgumentCaptor.forClass(BuildServerListener.class);
    Mockito.verify(eventDispatcher).addListener(listener.capture());
    myBuildServerListener = listener.getValue();
  }

  /**
   * Fires {@code buildEnded} while a refresh of the build is in flight, then sends a request for a build with the same ID,
   * as after a new start: it is refreshed rather than refused as concurrent.
   */
  private void verifyListenerDropsRefreshInFlight(@NotNull Runnable buildEnded) throws Exception {
    givenGrant("true", new GrantedAwsConnection(null, "CONN_A", null));
    BlockedRequest first = startRequestBlockedInCredentialsRequest(() -> credentialsWithSecret("SECRET_FIRST"));

    buildEnded.run();
    givenNewResponse();
    myController.doHandle(myRequest, myResponse);
    first.finish();

    Mockito.verify(myResponse).setStatus(HttpServletResponse.SC_OK);
    then(decode(myBody.toString())).contains(SECRET_AFTER_BLOCKED);
    Mockito.verify(first.myResponse).setStatus(HttpServletResponse.SC_OK);
    then(decode(first.myBody.toString())).contains("SECRET_FIRST");
    verifyCredentialsRequests(2);
  }

  /**
   * Starts a request in another thread and returns once its credentials request has begun; the credentials request
   * gives {@code outcome} after {@link BlockedRequest#finish()}, and any later one gives {@link #SECRET_AFTER_BLOCKED} at once.
   */
  @NotNull
  private BlockedRequest startRequestBlockedInCredentialsRequest(@NotNull Callable<ConnectionCredentials> outcome) throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean blocked = new AtomicBoolean();
    // doAnswer does not call the mock, so it does not enter the answer of a request already blocked in it.
    Mockito.doAnswer(invocation -> {
             if (blocked.getAndSet(true)) {
               return credentialsWithSecret(SECRET_AFTER_BLOCKED);
             }
             started.countDown();
             then(release.await(10, TimeUnit.SECONDS)).as("the test released the credentials request").isTrue();
             return outcome.call();
           }).when(myCredentialsManager).requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq("CONN_A"), ArgumentMatchers.any());
    HttpServletResponse response = myResponse;
    StringWriter body = myBody;
    Thread thread = new Thread(() -> {
      try {
        myController.doHandle(myRequest, response);
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    });
    thread.start();
    then(started.await(10, TimeUnit.SECONDS)).as("the credentials request began").isTrue();
    return new BlockedRequest(thread, release, response, body);
  }

  private static final class BlockedRequest {
    private final Thread myThread;
    private final CountDownLatch myRelease;
    private final HttpServletResponse myResponse;
    private final StringWriter myBody;

    private BlockedRequest(@NotNull Thread thread, @NotNull CountDownLatch release, @NotNull HttpServletResponse response, @NotNull StringWriter body) {
      myThread = thread;
      myRelease = release;
      myResponse = response;
      myBody = body;
    }

    private void finish() throws InterruptedException {
      myRelease.countDown();
      myThread.join(10_000);
      then(myThread.isAlive()).as("the request finished").isFalse();
    }
  }

  /**
   * Records the grant as build start does, with {@code value} as the configured value of the opt-in.
   */
  private void givenGrant(@NotNull String value, @NotNull GrantedAwsConnection... injectedConnections) {
    myConfiguredParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, value);
    BuildStartContext context = Mockito.mock(BuildStartContext.class);
    Mockito.when(context.getBuild()).thenReturn(myBuild);
    Mockito.when(context.getSharedParameters()).thenReturn(new HashMap<>());
    AwsCredentialsRefreshState.recordAtBuildStart(context, Arrays.asList(injectedConnections));
  }

  private void givenFeature(@NotNull String connectionId) {
    myFeatures.add(awsCredentialsFeature("FEATURE_" + myFeatures.size(), connectionId, null, null));
  }

  private void givenCredentials(@NotNull String connectionId, @NotNull String secret) throws ConnectionCredentialsException {
    ConnectionCredentials credentials = credentials("KEY_" + connectionId, secret, "TOKEN_" + connectionId, "eu-west-1", null);
    Mockito.when(myCredentialsManager.requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq(connectionId), ArgumentMatchers.any()))
           .thenReturn(credentials);
  }

  @NotNull
  private static ConnectionCredentials credentialsWithSecret(@NotNull String secret) {
    return credentials("KEY", secret, "TOKEN", "eu-west-1", null);
  }

  private void givenNewResponse() throws Exception {
    myResponse = Mockito.mock(HttpServletResponse.class);
    myBody = new StringWriter();
    Mockito.when(myResponse.getWriter()).thenReturn(new PrintWriter(myBody, true));
  }

  private void verifyError(int status, @NotNull String messagePart) {
    Mockito.verify(myResponse).setStatus(status);
    Mockito.verify(myResponse).setContentType(ArgumentMatchers.startsWith("text/plain"));
    then(myBody.toString()).contains(messagePart);
  }

  private void verifyNoCredentialsRequested() throws ConnectionCredentialsException {
    verifyCredentialsRequests(0);
  }

  private void verifyCredentialsRequests(int count) throws ConnectionCredentialsException {
    Mockito.verify(myCredentialsManager, Mockito.times(count)).requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
  }

  private void givenAuthenticatedBuild(@Nullable Long buildId) {
    Mockito.when(myRequest.getAttribute(WebAuthUtil.TEAM_CITY_AUTHENTICATED_BUILD)).thenReturn(buildId);
  }
}
