package jetbrains.buildServer.clouds.amazon.connector;

import java.io.IOException;
import jetbrains.buildServer.agent.AgentRunningBuild;
import org.jetbrains.annotations.NotNull;

/**
 * Requests new AWS credentials for a running build from the TeamCity server (TW-98735).
 */
public interface AwsCredentialsRefreshClient {
  /**
   * @return the Base64 encoded credentials file content, in the format of the build-start parameter
   * {@code __internal_aws_credentials}
   * @throws IOException when the request fails or the server does not answer with HTTP 200
   */
  @NotNull
  String requestEncodedCredentials(@NotNull AgentRunningBuild build) throws IOException;
}
