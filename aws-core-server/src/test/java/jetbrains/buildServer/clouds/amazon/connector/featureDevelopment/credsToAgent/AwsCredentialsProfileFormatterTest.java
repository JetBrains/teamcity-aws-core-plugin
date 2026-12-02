package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.nio.charset.StandardCharsets;
import java.util.*;
import jetbrains.buildServer.clouds.amazon.connector.impl.AwsConnectionCredentials;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.BuildStartContext;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import jetbrains.buildServer.serverSide.oauth.aws.AwsConnectionProvider;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnectionCredentialsConstants.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

public class AwsCredentialsProfileFormatterTest {

  @Test
  public void one_profile_has_all_values() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Collections.singletonList(
      credentials("KEY", "SECRET", "TOKEN", "eu-west-1", "my-profile"))));

    assertTrue(content.startsWith("[my-profile]\n"), content);
    assertTrue(content.contains("aws_access_key_id=KEY\n"), content);
    assertTrue(content.contains("aws_secret_access_key=SECRET\n"), content);
    assertTrue(content.contains("aws_session_token=TOKEN\n"), content);
    assertTrue(content.contains("region=eu-west-1\n"), content);
    assertTrue(content.endsWith("\n"), content);
  }

  @Test
  public void missing_profile_name_uses_default() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Collections.singletonList(
      credentials("KEY", "SECRET", "TOKEN", "eu-west-1", null))));

    assertTrue(content.startsWith("[default]\n"), content);
  }

  @Test
  public void two_profiles_keep_feature_order() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Arrays.asList(
      credentials("KEY_A", "SECRET_A", "TOKEN_A", "eu-west-1", "first"),
      credentials("KEY_B", "SECRET_B", "TOKEN_B", "eu-west-2", "second"))));

    int first = content.indexOf("[first]");
    int second = content.indexOf("[second]");
    assertTrue(first == 0 && second > first, content);
    assertTrue(content.substring(first, second).contains("aws_access_key_id=KEY_A\n"), content);
    assertTrue(content.substring(second).contains("aws_access_key_id=KEY_B\n"), content);
  }

  @Test
  public void static_keys_have_no_session_token_line() {
    String content = decode(AwsCredentialsProfileFormatter.encodeProfiles(Collections.singletonList(
      credentials("KEY", "SECRET", null, "eu-west-1", "my-profile"))));

    assertFalse(content.contains(AwsConnBuildFeatureParams.AWS_SESSION_TOKEN_CONFIG_FILE_PARAM), content);
  }

  @Test
  public void output_equals_what_the_build_start_injector_writes() {
    List<ConnectionCredentials> connectionsCredentials = Arrays.asList(
      credentials("KEY_A", "SECRET_A", "TOKEN_A", "eu-west-1", null),
      credentials("KEY_B", "SECRET_B", null, "eu-west-2", "second"));

    Map<String, String> sharedParameters = new HashMap<>();
    BuildStartContext context = mock(BuildStartContext.class);
    when(context.getSharedParameters()).thenReturn(sharedParameters);
    doAnswer(invocation -> sharedParameters.put(invocation.getArgument(0), invocation.getArgument(1)))
      .when(context).addSharedParameter(anyString(), anyString());

    AwsCredentialsInjector injector = new AwsCredentialsInjector();
    for (ConnectionCredentials connectionCredentials : connectionsCredentials) {
      injector.injectCredentials(context, new AwsConnectionCredentials(connectionCredentials),
                                 connectionCredentials.getProperties().get(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM));
    }

    assertEquals(decode(AwsCredentialsProfileFormatter.encodeProfiles(connectionsCredentials)),
                 decode(sharedParameters.get(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT)));
  }

  @NotNull
  static ConnectionCredentials credentials(@NotNull String accessKey, @NotNull String secretKey, @Nullable String sessionToken,
                                           @NotNull String region, @Nullable String profileName) {
    Map<String, String> properties = new HashMap<>();
    properties.put(ACCESS_KEY_ID, accessKey);
    properties.put(SECRET_ACCESS_KEY, secretKey);
    if (sessionToken != null) {
      properties.put(SESSION_TOKEN, sessionToken);
    }
    properties.put(REGION, region);
    if (profileName != null) {
      properties.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileName);
    }
    return new ConnectionCredentials() {
      @NotNull
      @Override
      public Map<String, String> getProperties() {
        return properties;
      }

      @NotNull
      @Override
      public String getProviderType() {
        return AwsConnectionProvider.TYPE;
      }
    };
  }

  @NotNull
  static String decode(@NotNull String encoded) {
    return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
  }
}
