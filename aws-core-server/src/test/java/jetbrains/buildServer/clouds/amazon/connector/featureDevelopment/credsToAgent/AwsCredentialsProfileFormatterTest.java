package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.*;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.clouds.amazon.connector.impl.AwsConnectionCredentials;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.BuildStartContext;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsTestUtils.credentials;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsTestUtils.decode;

public class AwsCredentialsProfileFormatterTest extends BaseTestCase {

  @Test
  public void one_profile_has_all_values() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Collections.singletonList(
      credentials("KEY", "SECRET", "TOKEN", "eu-west-1", "my-profile"))));

    Assert.assertTrue(content.startsWith("[my-profile]\n"), content);
    Assert.assertTrue(content.contains("aws_access_key_id=KEY\n"), content);
    Assert.assertTrue(content.contains("aws_secret_access_key=SECRET\n"), content);
    Assert.assertTrue(content.contains("aws_session_token=TOKEN\n"), content);
    Assert.assertTrue(content.contains("region=eu-west-1\n"), content);
    Assert.assertTrue(content.endsWith("\n"), content);
  }

  @Test
  public void missing_profile_name_uses_default() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Collections.singletonList(
      credentials("KEY", "SECRET", "TOKEN", "eu-west-1", null))));

    Assert.assertTrue(content.startsWith("[default]\n"), content);
  }

  @Test
  public void two_profiles_keep_feature_order() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Arrays.asList(
      credentials("KEY_A", "SECRET_A", "TOKEN_A", "eu-west-1", "first"),
      credentials("KEY_B", "SECRET_B", "TOKEN_B", "eu-west-2", "second"))));

    int first = content.indexOf("[first]");
    int second = content.indexOf("[second]");
    Assert.assertTrue(first == 0 && second > first, content);
    Assert.assertTrue(content.substring(first, second).contains("aws_access_key_id=KEY_A\n"), content);
    Assert.assertTrue(content.substring(second).contains("aws_access_key_id=KEY_B\n"), content);
  }

  @Test
  public void static_keys_have_no_session_token_line() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Collections.singletonList(
      credentials("KEY", "SECRET", null, "eu-west-1", "my-profile"))));

    Assert.assertFalse(content.contains(AwsConnBuildFeatureParams.AWS_SESSION_TOKEN_CONFIG_FILE_PARAM), content);
  }

  @Test
  public void output_equals_what_the_build_start_injector_writes() {
    List<ConnectionCredentials> connectionsCredentials = Arrays.asList(
      credentials("KEY_A", "SECRET_A", "TOKEN_A", "eu-west-1", null),
      credentials("KEY_B", "SECRET_B", null, "eu-west-2", "second"));

    Map<String, String> sharedParameters = new HashMap<>();
    BuildStartContext context = Mockito.mock(BuildStartContext.class);
    Mockito.when(context.getSharedParameters()).thenReturn(sharedParameters);
    Mockito.doAnswer(invocation -> sharedParameters.put(invocation.getArgument(0), invocation.getArgument(1)))
      .when(context).addSharedParameter(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());

    AwsCredentialsInjector injector = new AwsCredentialsInjector();
    for (ConnectionCredentials connectionCredentials : connectionsCredentials) {
      injector.injectCredentials(context, new AwsConnectionCredentials(connectionCredentials),
                                 connectionCredentials.getProperties().get(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM));
    }

    Assert.assertEquals(decode(AwsCredentialsProfileFormatter.encodeProfiles(connectionsCredentials)),
                 decode(sharedParameters.get(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT)));
  }
}
