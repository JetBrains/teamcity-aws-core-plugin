package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.Collection;
import java.util.List;

import jetbrains.buildServer.BuildProblemData;
import jetbrains.buildServer.clouds.amazon.connector.LinkedAwsConnectionProvider;
import jetbrains.buildServer.clouds.amazon.connector.impl.AwsConnectionCredentials;
import jetbrains.buildServer.log.Loggers;
import jetbrains.buildServer.serverSide.BuildStartContext;
import jetbrains.buildServer.serverSide.BuildStartContextProcessor;
import jetbrains.buildServer.serverSide.SBuildFeatureDescriptor;
import jetbrains.buildServer.serverSide.SRunningBuild;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import org.jetbrains.annotations.NotNull;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams.*;

public class InjectAwsCredentialsToTheBuildContext implements BuildStartContextProcessor {
  private final AwsCredentialsInjector myAwsCredentialsInjector;
  @NotNull
  private final LinkedAwsConnectionProvider myLinkedAwsConnectionProvider;

  private final String INJECT_CREDENTIALS_PROBLEM_ID = "InjectAwsCredentials";

  public InjectAwsCredentialsToTheBuildContext(@NotNull final LinkedAwsConnectionProvider linkedAwsConnectionProvider) {
    myAwsCredentialsInjector = new AwsCredentialsInjector();
    myLinkedAwsConnectionProvider = linkedAwsConnectionProvider;
  }

  @Override
  public void updateParameters(@NotNull BuildStartContext context) {
    Collection<SBuildFeatureDescriptor> awsCredentialsBuildFeatures = AwsConnToAgentBuildFeature.getAwsConnectionsToExpose(context.getBuild());
    if (!awsCredentialsBuildFeatures.isEmpty()) {
      Loggers.CLOUD.debug(String.format("Build with id: <%s> has AWS Connection to inject, looking for AWS Connection...", context.getBuild().getBuildId()));
      try {
        BuildAwsCredentialsProvider.validateAwsCredentialsBuildFeatures(awsCredentialsBuildFeatures);

        List<ConnectionCredentials> linkedAwsConnectionCredentials = myLinkedAwsConnectionProvider.getConnectionCredentialsFromBuild(context.getBuild());
        if (linkedAwsConnectionCredentials.isEmpty()) {
          finishBuildWithProblem(context, BuildAwsCredentialsProvider.NO_ACCESSIBLE_CONNECTIONS_MESSAGE);
          return;
        }

        for (ConnectionCredentials connectionCredentials : linkedAwsConnectionCredentials) {
          String awsProfileName = connectionCredentials.getProperties().get(AWS_PROFILE_NAME_PARAM);
          myAwsCredentialsInjector.injectCredentials(context, new AwsConnectionCredentials(connectionCredentials), awsProfileName);
        }

      } catch (ConnectionCredentialsException e) {
        String warningMessage = "Failed to inject AWS Connection to a build: " + e.getMessage();
        Loggers.CLOUD.warnAndDebugDetails(warningMessage, e);
        finishBuildWithProblem(context, warningMessage);
      }
    }
  }

  private void finishBuildWithProblem(@NotNull BuildStartContext context, @NotNull String message) {
    final SRunningBuild build = context.getBuild();
    build.addBuildProblem(
      BuildProblemData.createBuildProblem(
        INJECT_CREDENTIALS_PROBLEM_ID,
        INJECT_CREDENTIALS_PROBLEM_ID,
        message
      )
    );
    build.stop(null, message);
  }
}
