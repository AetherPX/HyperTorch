package io.github.aetherpx.hyperostorch;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public final class TorchApplication extends Application {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor worker = Executors.newSingleThreadExecutor();
    private final Set<Runnable> serviceObservers = new LinkedHashSet<>();
    private final Set<Runnable> restartObservers = new LinkedHashSet<>();
    private XposedService service;
    private ScopeRestart.Result restartResult = new ScopeRestart.Result(0);
    private boolean restarting;

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService bound) {
                main.post(() -> setService(bound));
            }

            @Override
            public void onServiceDied(XposedService dead) {
                main.post(() -> {
                    if (service == dead) {
                        setService(null);
                    }
                });
            }
        });
    }

    XposedService service() {
        return service;
    }

    Executor worker() {
        return worker;
    }

    void addServiceObserver(Runnable observer) {
        serviceObservers.add(observer);
        observer.run();
    }

    void removeServiceObserver(Runnable observer) {
        serviceObservers.remove(observer);
    }

    void addRestartObserver(Runnable observer) {
        restartObservers.add(observer);
    }

    void removeRestartObserver(Runnable observer) {
        restartObservers.remove(observer);
    }

    boolean restarting() {
        return restarting;
    }

    ScopeRestart.Result restartResult() {
        return restartResult;
    }

    void restartScope() {
        XposedService bound = service;
        if (bound == null || restarting) {
            return;
        }
        restarting = true;
        setRestartResult(new ScopeRestart.Result(R.string.restart_busy));
        // A root prompt can outlive the Activity or take much longer than a preference write.
        new Thread(() -> {
            ScopeRestart.Result result = ScopeRestart.run(this, bound);
            main.post(() -> {
                restarting = false;
                setRestartResult(result);
            });
        }, "restart-scope").start();
    }

    private void setRestartResult(ScopeRestart.Result result) {
        restartResult = result;
        for (Runnable observer : restartObservers) {
            observer.run();
        }
    }

    private void setService(XposedService value) {
        service = value;
        for (Runnable observer : serviceObservers) {
            observer.run();
        }
    }
}
