package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * An AWS connection whose credentials a build received at build start, as the per-step refresh reissues them: the
 * connection ID as resolved at build start, the AWS profile name and the session duration in minutes of its AWS
 * Credentials build feature. It holds no secrets.
 *
 * @param profileName            the profile name the build feature sets, or {@code null} for the {@code default} profile
 * @param connectionId           the connection ID as resolved at build start
 * @param sessionDurationMinutes the session duration in minutes the build feature sets, or {@code null} for the connection's own
 */
record GrantedAwsConnection(@Nullable String profileName, @NotNull String connectionId, @Nullable String sessionDurationMinutes) {
}
