package dev.orderhub.flow;

import dev.orderhub.scheduler.PluginScheduler;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.bukkit.Location;
import org.bukkit.entity.Entity;

/**
 * Wie auf dem Server: Aufgaben, die per {@code tryRunOn} kommen (Chat-Eingaben), laufen nicht im
 * Chat-Thread, sondern erst, wenn der Test "tickt". Alles andere geht an den Delegaten.
 */
final class MarshallingScheduler implements PluginScheduler {

  private final PluginScheduler delegate;
  private final ConcurrentLinkedQueue<Runnable> entityTasks = new ConcurrentLinkedQueue<>();

  MarshallingScheduler(PluginScheduler delegate) {
    this.delegate = delegate;
  }

  /** Wartet bis zu drei Sekunden auf eine Aufgabe und fuehrt sie aus. */
  void runNext() {
    long until = System.currentTimeMillis() + 3000;
    while (System.currentTimeMillis() < until) {
      Runnable task = entityTasks.poll();
      if (task != null) {
        task.run();
        return;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  @Override
  public void runAt(Location location, Runnable task) {
    delegate.runAt(location, task);
  }

  @Override
  public boolean runOn(Entity entity, Runnable task) {
    return delegate.runOn(entity, task);
  }

  @Override
  public boolean tryRunOn(Entity entity, Runnable task) {
    entityTasks.add(task);
    return true;
  }

  @Override
  public void runGlobal(Runnable task) {
    delegate.runGlobal(task);
  }

  @Override
  public void runLater(Runnable task, long delayTicks) {
    delegate.runLater(task, delayTicks);
  }

  @Override
  public void runTimer(Runnable task, long initialDelayTicks, long periodTicks) {}

  @Override
  public void runAsync(Runnable task) {
    delegate.runAsync(task);
  }

  @Override
  public void runAsyncRepeating(Runnable task, long initialDelayMillis, long periodMillis) {}

  @Override
  public void cancelAll() {}
}
