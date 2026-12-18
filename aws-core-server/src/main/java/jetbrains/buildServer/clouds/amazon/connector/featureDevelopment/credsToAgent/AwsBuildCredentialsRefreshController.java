package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import jetbrains.buildServer.controllers.BaseController;
import jetbrains.buildServer.log.Loggers;
import jetbrains.buildServer.serverSide.BuildServerAdapter;
import jetbrains.buildServer.serverSide.BuildServerListener;
import jetbrains.buildServer.serverSide.RunningBuildsManager;
import jetbrains.buildServer.serverSide.SRunningBuild;
import jetbrains.buildServer.serverSide.impl.LogUtil;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.util.EventDispatcher;
import jetbrains.buildServer.web.openapi.WebControllerManager;
import jetbrains.buildServer.web.util.WebAuthUtil;
import jetbrains.buildServer.web.util.WebUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.web.servlet.ModelAndView;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.*;

/**
 * Gives a running build, authenticated with its build credentials, new AWS credentials for the connections granted to
 * it at build start, in the format of the build-start parameter {@code __internal_aws_credentials} (TW-98735).
 * It runs one refresh at a time per build and answers a concurrent request with 503, so one build cannot flood the
 * server and STS; every refresh asks each granted connection for a new session. The response body holds secrets: it is
 * never logged.
 */
public class AwsBuildCredentialsRefreshController extends BaseController {
  @NotNull
  private final RunningBuildsManager myRunningBuildsManager;
  @NotNull
  private final BuildAwsCredentialsProvider myBuildAwsCredentialsProvider;
  /** The builds with a refresh in flight, each with the request that runs it. */
  private final ConcurrentMap<Long, RefreshingRequest> myRefreshesInFlight = new ConcurrentHashMap<>();

  public AwsBuildCredentialsRefreshController(@NotNull final WebControllerManager webControllerManager,
                                              @NotNull final RunningBuildsManager runningBuildsManager,
                                              @NotNull final BuildAwsCredentialsProvider buildAwsCredentialsProvider,
                                              @NotNull final EventDispatcher<BuildServerListener> buildServerEventDispatcher) {
    myRunningBuildsManager = runningBuildsManager;
    myBuildAwsCredentialsProvider = buildAwsCredentialsProvider;
    buildServerEventDispatcher.addListener(new BuildServerAdapter() {
      @Override
      public void buildFinished(@NotNull final SRunningBuild build) {
        myRefreshesInFlight.remove(build.getBuildId());
      }

      @Override
      public void buildInterrupted(@NotNull final SRunningBuild build) {
        myRefreshesInFlight.remove(build.getBuildId());
      }
    });
    webControllerManager.registerController(REFRESH_CONTROLLER_PATH, this);
  }

  @Nullable
  @Override
  protected ModelAndView doHandle(@NotNull final HttpServletRequest request, @NotNull final HttpServletResponse response) throws Exception {
    if (!isPost(request)) {
      return sendError(response, null, HttpServletResponse.SC_METHOD_NOT_ALLOWED, request.getMethod() + " not allowed");
    }

    // The authentication interceptors check the build credentials of the request and set the build it belongs to.
    Long buildId = WebAuthUtil.getAuthenticatedBuildId(request);
    if (buildId == null) {
      return sendError(response, null, HttpServletResponse.SC_UNAUTHORIZED, "The request is not authenticated with build credentials");
    }

    SRunningBuild runningBuild = myRunningBuildsManager.findRunningBuildById(buildId);
    if (runningBuild == null) {
      return sendError(response, null, HttpServletResponse.SC_BAD_REQUEST, "The request does not belong to a running build");
    }

    List<GrantedAwsConnection> grantedConnections = AwsCredentialsRefreshState.getGrantedConnections(runningBuild);
    if (grantedConnections == null) {
      response.setHeader(REFRESH_STATUS_HEADER, REFRESH_UNAVAILABLE);
      return sendError(response, runningBuild, HttpServletResponse.SC_NOT_FOUND,
                       "The build has no AWS credentials refresh grant. The build has no AWS Credentials build feature, " + REFRESH_BEFORE_EACH_STEP_PARAM +
                       " was not true when the build started, the build started before the plugin recorded grants, or the grant record is unreadable");
    }

    final String encodedCredentials;
    try {
      encodedCredentials = refreshUnlessInFlight(runningBuild, grantedConnections);
    } catch (RefreshInProgressException e) {
      // No refresh status header: the agent treats the answer as temporary and tries again before a later step.
      return sendError(response, runningBuild, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Another AWS credentials refresh of the build is in progress");
    } catch (ConnectionCredentialsException | RuntimeException e) {
      // The credential holders call STS directly, so an AWS SDK exception arrives unchecked.
      Loggers.CLOUD.warnAndDebugDetails("Failed to refresh AWS credentials for build " + LogUtil.describe(runningBuild) + ": " + e.getMessage(), e);
      return sendError(response, runningBuild, HttpServletResponse.SC_BAD_GATEWAY, "Failed to refresh AWS credentials: " + e.getMessage());
    }

    Loggers.CLOUD.info("Refreshed AWS credentials for build " + LogUtil.describe(runningBuild));
    WebUtil.sendTextPlain(response, HttpServletResponse.SC_OK, encodedCredentials);
    return null;
  }

  @NotNull
  private String refreshUnlessInFlight(@NotNull final SRunningBuild build, @NotNull final List<GrantedAwsConnection> grantedConnections)
    throws ConnectionCredentialsException, RefreshInProgressException {
    RefreshingRequest request = new RefreshingRequest();
    if (myRefreshesInFlight.putIfAbsent(build.getBuildId(), request) != null) {
      throw new RefreshInProgressException();
    }
    try {
      return myBuildAwsCredentialsProvider.getEncodedCredentials(build, grantedConnections);
    } finally {
      // Removing only this request's record keeps the record of a request that started after the build's listener
      // removed this one.
      myRefreshesInFlight.remove(build.getBuildId(), request);
    }
  }

  /**
   * Writes the message as a plain text body. {@link HttpServletResponse#sendError(int, String)} would render the
   * servlet container's HTML error page, which does not show the message, and the agent reports this body in the build log.
   */
  @Nullable
  private static ModelAndView sendError(@NotNull final HttpServletResponse response, @Nullable final SRunningBuild build, final int status, @NotNull final String message)
    throws IOException {
    Loggers.CLOUD.debug("AWS credentials refresh request" + (build == null ? "" : " of build " + LogUtil.describe(build)) + " rejected with status " + status + ": " + message);
    WebUtil.sendTextPlain(response, status, message);
    return null;
  }

  /** The request that runs the refresh in flight of a build; records are compared by identity. */
  private static final class RefreshingRequest {
  }

  private static final class RefreshInProgressException extends Exception {
  }
}
