package jetbrains.buildServer.clouds.amazon.connector.impl.defaultProviderType;

import com.google.common.collect.ImmutableMap;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.ExtendableServiceLocator;
import jetbrains.buildServer.clouds.amazon.connector.AwsConnectorFactory;
import jetbrains.buildServer.clouds.amazon.connector.impl.AwsConnectionCredentials;
import jetbrains.buildServer.serverSide.SProject;
import jetbrains.buildServer.serverSide.connections.ConnectionDescriptor;
import jetbrains.buildServer.serverSide.connections.aws.impl.AwsConnectionCredentialsFactoryImpl;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.util.TestFor;
import jetbrains.buildServer.util.cache.ResetCacheRegister;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.testng.annotations.Test;
import software.amazon.awssdk.core.SdkSystemSetting;
import software.amazon.awssdk.profiles.ProfileFileSystemSetting;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.util.HttpResourcesUtils;
import software.amazon.awssdk.regions.util.ResourcesEndpointProvider;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.utils.SystemSetting;
import software.amazon.awssdk.utils.internal.SystemSettingUtils;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants.CREDENTIALS_TYPE_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants.DEFAULT_CREDS_PROVIDER_FEATURE_PROPERTY_NAME;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants.DEFAULT_PROVIDER_CREDENTIALS_TYPE;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnectionCredentialsConstants.REGION;
import static jetbrains.buildServer.testUtils.TestUtils.createConnectionDescriptor;
import static org.assertj.core.api.BDDAssertions.then;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

public class MultipartPresigningCredentialsTest extends BaseTestCase {
  private static final String ROLE_PATH = "/latest/meta-data/iam/security-credentials/";

  @Test
  @TestFor(issues = "TW-103014")
  public void reusesInstanceProfileCredentialsAcrossUploadPartsAndRefreshesThem() throws Exception {
    setInternalProperty(DEFAULT_CREDS_PROVIDER_FEATURE_PROPERTY_NAME, true);
    String emptyProfile = createTempFile().getAbsolutePath();
    Clock clock = Mockito.mock(Clock.class);
    Instant start = Instant.parse("2026-01-01T00:00:00Z");
    when(clock.instant()).thenReturn(start);

    AtomicInteger credentialReads = new AtomicInteger();
    HttpResourcesUtils metadata = Mockito.mock(HttpResourcesUtils.class);
    when(metadata.readResource(any(ResourcesEndpointProvider.class), Mockito.eq("PUT"))).thenReturn("metadata-token");
    when(metadata.readResource(any(ResourcesEndpointProvider.class))).thenAnswer(invocation -> {
      String path = invocation.<ResourcesEndpointProvider>getArgument(0).endpoint().getPath();
      if (ROLE_PATH.equals(path)) {
        return "artifact-role";
      }
      then(path).isEqualTo(ROLE_PATH + "artifact-role");
      return "{\"AccessKeyId\":\"test-access-key\",\"SecretAccessKey\":\"test-secret-key\",\"Token\":\"session-"
             + credentialReads.incrementAndGet() + "\",\"Expiration\":\"" + clock.instant().plus(1, ChronoUnit.HOURS) + "\"}";
    });

    AwsConnectionCredentialsFactoryImpl factory = new AwsConnectionCredentialsFactoryImpl(Mockito.mock(ExtendableServiceLocator.class));
    SProject project = Mockito.mock(SProject.class);
    when(project.getProjectId()).thenReturn("project");
    ConnectionDescriptor connection = createConnectionDescriptor("project", "aws-connection", ImmutableMap.of(
      CREDENTIALS_TYPE_PARAM, DEFAULT_PROVIDER_CREDENTIALS_TYPE,
      REGION, Region.US_EAST_1.id()
    ));

    String accessKeyProperty = SdkSystemSetting.AWS_ACCESS_KEY_ID.property();
    String previousAccessKey = System.clearProperty(accessKeyProperty);
    try (MockedStatic<Clock> clocks = mockStatic(Clock.class, CALLS_REAL_METHODS);
         MockedStatic<HttpResourcesUtils> http = mockStatic(HttpResourcesUtils.class);
         MockedStatic<SystemSettingUtils> settings = mockStatic(SystemSettingUtils.class, CALLS_REAL_METHODS);
         DefaultCredentialsProviderCache cache = new DefaultCredentialsProviderCache(Mockito.mock(ResetCacheRegister.class))) {
      new DefaultProviderCredentialsBuilder(Mockito.mock(AwsConnectorFactory.class), factory, cache);
      clocks.when(Clock::systemUTC).thenReturn(clock);
      http.when(HttpResourcesUtils::instance).thenReturn(metadata);
      // Force the chain to reach IMDS regardless of the host's AWS configuration.
      settings.when(() -> SystemSettingUtils.resolveSetting(any(SystemSetting.class)))
              .thenAnswer(invocation -> Optional.ofNullable(invocation.<SystemSetting>getArgument(0).defaultValue()));
      settings.when(() -> SystemSettingUtils.resolveNonDefaultSetting(any(SystemSetting.class))).thenReturn(Optional.empty());
      settings.when(() -> SystemSettingUtils.resolveEnvironmentVariable(anyString())).thenReturn(Optional.empty());
      settings.when(() -> SystemSettingUtils.resolveSetting(ProfileFileSystemSetting.AWS_CONFIG_FILE)).thenReturn(Optional.of(emptyProfile));
      settings.when(() -> SystemSettingUtils.resolveSetting(ProfileFileSystemSetting.AWS_SHARED_CREDENTIALS_FILE)).thenReturn(Optional.of(emptyProfile));

      List<String> tokens = new ArrayList<>();
      for (int part = 1; part <= 3; part++) {
        tokens.add(presignPart(factory, project, connection, part));
      }
      then(credentialReads.get()).as("IMDS credential reads for three upload parts").isEqualTo(1);
      then(tokens).containsExactly("session-1", "session-1", "session-1");

      when(clock.instant()).thenReturn(start.plus(1, ChronoUnit.HOURS));
      then(presignPart(factory, project, connection, 4)).isEqualTo("session-2");
      then(credentialReads.get()).as("IMDS credential reads after session expiry").isEqualTo(2);
    } finally {
      if (previousAccessKey != null) {
        System.setProperty(accessKeyProperty, previousAccessKey);
      }
    }
  }

  private static String presignPart(AwsConnectionCredentialsFactoryImpl factory,
                                    SProject project,
                                    ConnectionDescriptor connection,
                                    int partNumber) throws ConnectionCredentialsException {
    AwsConnectionCredentials credentials = new AwsConnectionCredentials(factory.requestCredentials(project, connection));
    UploadPartRequest part = UploadPartRequest.builder()
                                              .bucket("artifact-bucket")
                                              .key("artifact.zip")
                                              .uploadId("multipart-upload")
                                              .partNumber(partNumber)
                                              .build();
    try (S3Presigner presigner = S3Presigner.builder()
                                            .region(Region.of(credentials.getAwsRegion()))
                                            .credentialsProvider(credentials.toAWSCredentialsProvider())
                                            .build()) {
      return presigner.presignUploadPart(request -> request.signatureDuration(Duration.ofMinutes(10))
                                                           .uploadPartRequest(part))
                      .httpRequest().firstMatchingRawQueryParameter("X-Amz-Security-Token").orElseThrow(AssertionError::new);
    }
  }
}
