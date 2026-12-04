package io.github.mcurcio.bifromq.kubernetesauth.kube;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Daemon threads that carry the class loader current where the factory was made as their context
 * class loader. Made inside the plugin context's init(), that is the plugin's class loader, so
 * ServiceLoader lookups (fabric8, jackson) on these threads see the plugin jar.
 */
final class PluginThreads implements ThreadFactory {

  private final String prefix;
  private final ClassLoader contextLoader;
  private final AtomicInteger count = new AtomicInteger();

  PluginThreads(String prefix) {
    this.prefix = prefix;
    this.contextLoader = Thread.currentThread().getContextClassLoader();
  }

  @Override
  public Thread newThread(Runnable runnable) {
    Thread thread = new Thread(runnable, prefix + "-" + count.incrementAndGet());
    thread.setDaemon(true);
    thread.setContextClassLoader(contextLoader);
    return thread;
  }
}
