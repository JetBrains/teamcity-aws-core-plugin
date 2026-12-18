package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jetbrains.buildServer.log.Loggers;
import jetbrains.buildServer.serverSide.BuildPromotionEx;
import jetbrains.buildServer.serverSide.BuildStartContext;
import jetbrains.buildServer.serverSide.CustomDataStorage;
import jetbrains.buildServer.serverSide.RunningBuildEx;
import jetbrains.buildServer.serverSide.SRunningBuild;
import jetbrains.buildServer.serverSide.impl.LogUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.REFRESH_BEFORE_EACH_STEP_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.REFRESH_GRANTED_PARAM;

/**
 * The refresh grant: whether a build may refresh its AWS credentials and for which connections, decided when the
 * build starts. A running build can change its own parameters with {@code ##teamcity[setParameter]}, so the refresh
 * reads only this record, which service messages cannot write, and never the build features or parameters again.
 */
final class AwsCredentialsRefreshState {
  static final String CONNECTION_COUNT_KEY = "awsConnections";
  private static final String CONNECTION_KEY_PREFIX = "awsConnection.";
  private static final String CONNECTION_ID_KEY = ".id";
  private static final String PROFILE_NAME_KEY = ".profile";
  private static final String SESSION_DURATION_MINUTES_KEY = ".sessionDurationMinutes";

  private AwsCredentialsRefreshState() {
  }

  /**
   * When the build opted in, records the connections whose credentials build start injected, and tells the agent with
   * {@link jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams#REFRESH_GRANTED_PARAM}.
   * <p>
   * TeamCity can prepare a build for an agent more than once, as when it serializes the build for executor mode. Each
   * time replaces the record with the connections injected then, and removes it when the build no longer opts in. A
   * running build cannot change the opt-in, so each time gives the same decision.
   */
  static void recordAtBuildStart(@NotNull final BuildStartContext context, @NotNull final List<GrantedAwsConnection> injectedConnections) {
    RunningBuildEx build = (RunningBuildEx)context.getBuild();
    boolean granted = isOptedIn(build);

    Map<String, String> values = new HashMap<>();
    if (granted) {
      values.put(CONNECTION_COUNT_KEY, String.valueOf(injectedConnections.size()));
      for (int i = 0; i < injectedConnections.size(); i++) {
        GrantedAwsConnection connection = injectedConnections.get(i);
        values.put(connectionKey(i, CONNECTION_ID_KEY), connection.connectionId());
        putIfNotNull(values, connectionKey(i, PROFILE_NAME_KEY), connection.profileName());
        putIfNotNull(values, connectionKey(i, SESSION_DURATION_MINUTES_KEY), connection.sessionDurationMinutes());
      }
    }

    // The build's temporary storage also holds the data of other features, which putValues would remove, so only the
    // keys of an earlier record that this one does not set are removed. Another node may have written the storage since
    // this node loaded it, and a flush on a stale copy would discard this record.
    CustomDataStorage storage = build.getTemporaryCustomDataStorage();
    storage.refresh();
    Set<String> staleKeys = staleRecordKeys(storage.getValues(), values.keySet());
    if (!values.isEmpty() || !staleKeys.isEmpty()) {
      storage.updateValues(values, staleKeys);
      storage.flush();
    }

    if (granted) {
      context.addSharedParameter(REFRESH_GRANTED_PARAM, "true");
    }
  }

  @NotNull
  private static Set<String> staleRecordKeys(@Nullable final Map<String, String> storedValues, @NotNull final Set<String> newKeys) {
    Set<String> staleKeys = new HashSet<>();
    if (storedValues != null) {
      for (String key : storedValues.keySet()) {
        if ((key.equals(CONNECTION_COUNT_KEY) || key.startsWith(CONNECTION_KEY_PREFIX)) && !newKeys.contains(key)) {
          staleKeys.add(key);
        }
      }
    }
    return staleKeys;
  }

  /**
   * @return the granted connections, or {@code null} when the build has no grant: it has no AWS Credentials build
   * feature, it did not opt in, it started before this plugin version recorded grants, or its record is corrupt
   */
  @Nullable
  static List<GrantedAwsConnection> getGrantedConnections(@NotNull final SRunningBuild build) {
    // The node that started the build may not be the node that answers the refresh, and a node keeps a loaded storage,
    // or its absence, until it syncs.
    CustomDataStorage storage = ((RunningBuildEx)build).getTemporaryCustomDataStorage();
    storage.refresh();
    Map<String, String> values = storage.getValues();
    if (values == null) {
      return null;
    }
    String count = values.get(CONNECTION_COUNT_KEY);
    if (count == null) {
      return null;
    }
    final int connectionCount;
    try {
      connectionCount = Integer.parseInt(count);
    } catch (NumberFormatException e) {
      return corruptGrant(build, "the connection count <" + count + "> is not a number");
    }
    List<GrantedAwsConnection> connections = new ArrayList<>();
    for (int i = 0; i < connectionCount; i++) {
      String connectionId = values.get(connectionKey(i, CONNECTION_ID_KEY));
      if (connectionId == null) {
        return corruptGrant(build, "connection " + i + " of " + connectionCount + " has no ID");
      }
      connections.add(new GrantedAwsConnection(values.get(connectionKey(i, PROFILE_NAME_KEY)),
                                               connectionId,
                                               values.get(connectionKey(i, SESSION_DURATION_MINUTES_KEY))));
    }
    return connections;
  }

  @Nullable
  private static List<GrantedAwsConnection> corruptGrant(@NotNull final SRunningBuild build, @NotNull final String reason) {
    Loggers.CLOUD.warn("Ignoring the corrupt AWS credentials refresh grant of build " + LogUtil.describe(build) + ": " + reason);
    return null;
  }

  @NotNull
  private static String connectionKey(final int index, @NotNull final String suffix) {
    return CONNECTION_KEY_PREFIX + index + suffix;
  }

  /**
   * Reads the opt-in from the build's configured parameters, or else from the server's internal properties. Neither
   * holds the parameters that a running build sets, and the value is not resolved: a reference is not {@code true}.
   */
  private static boolean isOptedIn(@NotNull final RunningBuildEx build) {
    return ((BuildPromotionEx)build.getBuildPromotion()).getBooleanInternalParameter(REFRESH_BEFORE_EACH_STEP_PARAM);
  }

  private static void putIfNotNull(@NotNull final Map<String, String> values, @NotNull final String key, @Nullable final String value) {
    if (value != null) {
      values.put(key, value);
    }
  }
}
