package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.serverSide.BuildStartContext;
import jetbrains.buildServer.serverSide.CustomDataStorage;
import jetbrains.buildServer.serverSide.RunningBuildEx;
import org.jetbrains.annotations.Nullable;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.REFRESH_BEFORE_EACH_STEP_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.REFRESH_GRANTED_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsTestUtils.givenConfiguredParameters;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsTestUtils.givenTemporaryCustomDataStorage;
import static org.assertj.core.api.BDDAssertions.then;

public class AwsCredentialsRefreshStateTest extends BaseTestCase {
  private static final List<GrantedAwsConnection> INJECTED = Arrays.asList(new GrantedAwsConnection(null, "CONN_A", "60"),
                                                                           new GrantedAwsConnection("second", "CONN_B", null));

  private RunningBuildEx myBuild;
  private BuildStartContext myContext;
  private Map<String, String> mySharedParameters;
  private Map<String, String> myConfiguredParameters;
  private Map<String, String> myTemporaryStorage;

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    myBuild = Mockito.mock(RunningBuildEx.class, Mockito.RETURNS_DEEP_STUBS);
    myTemporaryStorage = givenTemporaryCustomDataStorage(myBuild);
    myConfiguredParameters = new HashMap<>();
    givenConfiguredParameters(myBuild, myConfiguredParameters);

    mySharedParameters = new HashMap<>();
    myContext = Mockito.mock(BuildStartContext.class);
    Mockito.when(myContext.getBuild()).thenReturn(myBuild);
    Mockito.when(myContext.getSharedParameters()).thenReturn(mySharedParameters);
    Mockito.doAnswer(invocation -> mySharedParameters.put(invocation.getArgument(0), invocation.getArgument(1)))
           .when(myContext).addSharedParameter(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
  }

  @Test
  public void configured_true_grants_the_injected_connections() {
    givenConfiguredValue("true");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).containsExactlyElementsOf(INJECTED);
    then(mySharedParameters).containsEntry(REFRESH_GRANTED_PARAM, "true");
  }

  @Test
  public void configured_value_is_case_insensitive() {
    givenConfiguredValue("TRUE");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNotNull();
  }

  @Test
  public void configured_value_with_surrounding_spaces_is_true() {
    givenConfiguredValue(" true ");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNotNull();
  }

  @Test
  public void server_internal_property_grants_the_refresh() {
    setInternalProperty(REFRESH_BEFORE_EACH_STEP_PARAM, "true");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).containsExactlyElementsOf(INJECTED);
  }

  @Test
  public void configured_false_wins_over_the_server_internal_property() {
    setInternalProperty(REFRESH_BEFORE_EACH_STEP_PARAM, "true");
    givenConfiguredValue("false");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
  }

  @Test
  public void reference_to_a_parameter_that_is_true_keeps_the_refresh_off() {
    givenConfiguredValue("%refreshAws%");
    myConfiguredParameters.put("refreshAws", "true");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
  }

  @Test
  public void remote_parameter_reference_keeps_the_refresh_off() {
    givenConfiguredValue("%vault:aws/refresh%");
    mySharedParameters.put("vault:aws/refresh", "true");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
  }

  @Test
  public void value_that_only_the_build_start_parameters_hold_keeps_the_refresh_off() {
    // A build-start processor or a runtime value of the build cannot opt in.
    mySharedParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
    then(mySharedParameters).doesNotContainKey(REFRESH_GRANTED_PARAM);
  }

  @Test
  public void missing_value_gives_no_grant_and_no_parameter() {
    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
    then(mySharedParameters).doesNotContainKey(REFRESH_GRANTED_PARAM);
  }

  @Test
  public void false_value_gives_no_grant_and_no_parameter() {
    givenConfiguredValue("false");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
    then(mySharedParameters).doesNotContainKey(REFRESH_GRANTED_PARAM);
  }

  @Test
  public void record_keeps_the_other_values_of_the_temporary_storage() {
    myTemporaryStorage.put("otherFeature.value", "kept");
    givenConfiguredValue("true");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(myTemporaryStorage).containsEntry("otherFeature.value", "kept");
    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).containsExactlyElementsOf(INJECTED);
  }

  @Test
  public void preparing_the_build_again_records_the_connections_injected_then() {
    givenConfiguredValue("true");
    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);
    mySharedParameters.clear();

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, Collections.singletonList(new GrantedAwsConnection(null, "CONN_C", null)));

    // The first record set a session duration for connection 0 and had a connection 1; neither is left over.
    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).containsExactly(new GrantedAwsConnection(null, "CONN_C", null));
    then(myTemporaryStorage).containsOnlyKeys("awsConnections", "awsConnection.0.id");
    then(mySharedParameters).containsEntry(REFRESH_GRANTED_PARAM, "true");
  }

  @Test
  public void preparing_the_build_again_without_the_opt_in_removes_the_record() {
    myTemporaryStorage.put("otherFeature.value", "kept");
    givenConfiguredValue("true");
    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);
    mySharedParameters.clear();
    givenConfiguredValue("false");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
    then(myTemporaryStorage).containsOnlyKeys("otherFeature.value");
    then(mySharedParameters).doesNotContainKey(REFRESH_GRANTED_PARAM);
  }

  @Test
  public void build_that_started_before_the_record_has_no_grant() {
    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).isNull();
  }

  @Test
  public void grant_that_another_node_recorded_is_read_after_a_refresh_of_the_storage() {
    givenConfiguredValue("true");
    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);
    Map<String, String> recordedValues = new HashMap<>(myTemporaryStorage);
    // This node loaded the storage before the other node recorded the grant, and sees the record only after a refresh.
    Map<String, String> loadedValues = new HashMap<>();
    CustomDataStorage storage = Mockito.mock(CustomDataStorage.class);
    Mockito.when(storage.getValues()).thenAnswer(invocation -> new HashMap<>(loadedValues));
    Mockito.doAnswer(invocation -> {
      loadedValues.putAll(recordedValues);
      return null;
    }).when(storage).refresh();
    Mockito.when(myBuild.getTemporaryCustomDataStorage()).thenReturn(storage);

    then(AwsCredentialsRefreshState.getGrantedConnections(myBuild)).containsExactlyElementsOf(INJECTED);
  }

  @Test
  public void record_refreshes_the_storage_before_it_updates_it() {
    givenConfiguredValue("true");

    AwsCredentialsRefreshState.recordAtBuildStart(myContext, INJECTED);

    CustomDataStorage storage = myBuild.getTemporaryCustomDataStorage();
    InOrder inOrder = Mockito.inOrder(storage);
    inOrder.verify(storage).refresh();
    inOrder.verify(storage).getValues();
    inOrder.verify(storage).updateValues(ArgumentMatchers.any(), ArgumentMatchers.any());
    inOrder.verify(storage).flush();
  }

  private void givenConfiguredValue(@Nullable String value) {
    myConfiguredParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, value);
  }
}
