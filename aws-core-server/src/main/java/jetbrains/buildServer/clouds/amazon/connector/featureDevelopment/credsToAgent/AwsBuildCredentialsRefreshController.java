package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import jetbrains.buildServer.BuildAuthUtil;
import jetbrains.buildServer.controllers.BaseController;
import jetbrains.buildServer.controllers.interceptors.auth.util.AuthorizationHeader;
import jetbrains.buildServer.http.SimpleCredentials;
import jetbrains.buildServer.log.Loggers;
import jetbrains.buildServer.serverSide.RunningBuildsManager;
import jetbrains.buildServer.serverSide.SRunningBuild;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.util.StringUtil;
import jetbrains.buildServer.web.openapi.WebControllerManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.web.servlet.ModelAndView;

import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsRefreshParams.REFRESH_BEFORE_EACH_STEP_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsRefreshParams.REFRESH_CONTROLLER_PATH;

/**
 * Gives a running build new AWS credentials for its AWS Credentials build features (TW-98735).
 * The agent calls it before a build step when the build has {@link AwsCredentialsRefreshParams#REFRESH_BEFORE_EACH_STEP_PARAM}
 * set to {@code true}. It authenticates the request as the running build with HTTP basic auth, like the S3 pre-signed
 * URL controller does, and answers with the same Base64 encoded content as the build-start parameter
 * {@code __internal_aws_credentials}.
 * <p>
 * The response body holds secrets: it is never logged.
 */
public class AwsBuildCredentialsRefreshController extends BaseController {
  @NotNull
  private final RunningBuildsManager myRunningBuildsManager;
  @NotNull
  private final BuildAwsCredentialsProvider myBuildAwsCredentialsProvider;

  public AwsBuildCredentialsRefreshController(@NotNull final WebControllerManager webControllerManager,
                                              @NotNull final RunningBuildsManager runningBuildsManager,
                                              @NotNull final BuildAwsCredentialsProvider buildAwsCredentialsProvider) {
    myRunningBuildsManager = runningBuildsManager;
    myBuildAwsCredentialsProvider = buildAwsCredentialsProvider;
    webControllerManager.registerController(REFRESH_CONTROLLER_PATH, this);
  }

  @Nullable
  @Override
  protected ModelAndView doHandle(@NotNull final HttpServletRequest request, @NotNull final HttpServletResponse response) throws Exception {
    if (!isPost(request)) {
      return sendError(response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, request.getMethod() + " not allowed");
    }

    AuthorizationHeader header = AuthorizationHeader.getFrom(request);
    SimpleCredentials credentials = header == null ? null : header.getBasicAuthCredentials();
    if (credentials == null) {
      return sendError(response, HttpServletResponse.SC_UNAUTHORIZED, "No build credentials in the request");
    }

    long buildId = BuildAuthUtil.getBuildId(credentials.getUsername());
    SRunningBuild runningBuild = buildId == -1 ? null : myRunningBuildsManager.findRunningBuildById(buildId);
    if (runningBuild == null) {
      return sendError(response, HttpServletResponse.SC_BAD_REQUEST, "The request does not belong to a running build");
    }

    if (!StringUtil.areEqual(runningBuild.getAgentAccessCode(), credentials.getPassword())) {
      return sendError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid build credentials");
    }

    if (!"true".equalsIgnoreCase(runningBuild.getParametersProvider().get(REFRESH_BEFORE_EACH_STEP_PARAM))) {
      return sendError(response, HttpServletResponse.SC_FORBIDDEN, "The build does not set " + REFRESH_BEFORE_EACH_STEP_PARAM + " to true");
    }

    final String encodedCredentials;
    try {
      encodedCredentials = myBuildAwsCredentialsProvider.getEncodedCredentials(runningBuild);
    } catch (ConnectionCredentialsException e) {
      Loggers.CLOUD.warnAndDebugDetails("Failed to refresh AWS credentials for build with id: <" + runningBuild.getBuildId() + ">: " + e.getMessage(), e);
      return sendError(response, HttpServletResponse.SC_BAD_GATEWAY, "Failed to refresh AWS credentials: " + e.getMessage());
    }

    if (encodedCredentials == null) {
      return sendError(response, HttpServletResponse.SC_NOT_FOUND, "The build has no AWS Credentials build feature");
    }

    Loggers.CLOUD.debug("Refreshed AWS credentials for build with id: <" + runningBuild.getBuildId() + ">");
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType("text/plain; charset=" + StandardCharsets.UTF_8.name());
    response.getWriter().write(encodedCredentials);
    return null;
  }

  @Nullable
  private static ModelAndView sendError(@NotNull final HttpServletResponse response, final int status, @NotNull final String message) throws IOException {
    Loggers.CLOUD.debug("AWS credentials refresh request rejected with status " + status + ": " + message);
    response.sendError(status, message);
    return null;
  }
}
