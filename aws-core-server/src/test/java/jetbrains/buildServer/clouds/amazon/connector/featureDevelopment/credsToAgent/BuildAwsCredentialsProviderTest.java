package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.ArrayList;
import java.util.List;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.SBuildFeatureDescriptor;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsTestUtils.awsCredentialsFeature;
import static org.assertj.core.api.BDDAssertions.thenThrownBy;

/**
 * Checks of the build features that build start applies before it chooses the connections. The request itself is
 * tested through build start ({@link InjectAwsCredentialsToTheBuildContextTest}) and the refresh endpoint
 * ({@link AwsBuildCredentialsRefreshControllerTest}).
 */
public class BuildAwsCredentialsProviderTest extends BaseTestCase {
  private List<SBuildFeatureDescriptor> myFeatures;

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    myFeatures = new ArrayList<>();
  }

  @Test
  public void distinct_valid_profile_names_pass() throws ConnectionCredentialsException {
    givenFeature("CONN_A", null);
    givenFeature("CONN_B", "second");

    BuildAwsCredentialsProvider.validateAwsCredentialsBuildFeatures(myFeatures);
  }

  @Test
  public void duplicated_profile_names_throw() {
    givenFeature("CONN_A", "same");
    givenFeature("CONN_B", "same");

    thenThrownBy(() -> BuildAwsCredentialsProvider.validateAwsCredentialsBuildFeatures(myFeatures))
      .isInstanceOf(ConnectionCredentialsException.class)
      .hasMessageContaining("duplicated AWS Profile names: same");
  }

  @Test
  public void feature_without_a_profile_name_duplicates_the_default_profile() {
    givenFeature("CONN_A", null);
    givenFeature("CONN_B", "default");

    thenThrownBy(() -> BuildAwsCredentialsProvider.validateAwsCredentialsBuildFeatures(myFeatures))
      .hasMessageContaining("duplicated AWS Profile names: default");
  }

  @Test
  public void invalid_profile_name_throws() {
    givenFeature("CONN_A", "two words");

    thenThrownBy(() -> BuildAwsCredentialsProvider.validateAwsCredentialsBuildFeatures(myFeatures))
      .hasMessage(AwsConnBuildFeatureParams.AWS_PROFILE_ERROR);
  }

  private void givenFeature(@NotNull String connectionId, @Nullable String profileName) {
    myFeatures.add(awsCredentialsFeature("FEATURE_" + myFeatures.size(), connectionId, profileName, null));
  }
}
