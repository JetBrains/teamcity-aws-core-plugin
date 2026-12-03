package jetbrains.buildServer.clouds.amazon.connector.impl.defaultProviderType;

import java.util.Collections;
import java.util.List;
import jetbrains.buildServer.util.cache.ResetCacheHandler;
import jetbrains.buildServer.util.cache.ResetCacheRegister;
import jetbrains.buildServer.util.impl.Lazy;
import org.jetbrains.annotations.NotNull;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;

public final class DefaultCredentialsProviderCache implements AwsCredentialsProvider, ResetCacheHandler, AutoCloseable {
  private static final String CACHE_NAME = "AWS default credentials cache";

  private final Lazy<DefaultCredentialsProvider> myProvider = Lazy.create(() -> DefaultCredentialsProvider.builder()
    // Check credential sources in priority order on each lookup.
    .reuseLastProviderEnabled(false)
    .build());

  public DefaultCredentialsProviderCache(@NotNull ResetCacheRegister cacheRegister) {
    cacheRegister.registerHandler(this);
  }

  @Override
  public AwsCredentials resolveCredentials() {
    DefaultCredentialsProvider provider;
    synchronized (myProvider) {
      provider = myProvider.getValue();
    }
    return provider.resolveCredentials();
  }

  @NotNull
  @Override
  public List<String> listCaches() {
    return Collections.singletonList(CACHE_NAME);
  }

  @Override
  public boolean isEmpty(@NotNull String name) {
    return myProvider.getValueIfInitialized() == null;
  }

  @Override
  public void resetCache(@NotNull String name) {
    resetProvider();
  }

  @Override
  public void close() {
    resetProvider();
  }

  private void resetProvider() {
    DefaultCredentialsProvider previous;
    synchronized (myProvider) {
      previous = myProvider.getValueIfInitialized();
      myProvider.resetValue();
    }
    if (previous != null) {
      previous.close();
    }
  }
}
