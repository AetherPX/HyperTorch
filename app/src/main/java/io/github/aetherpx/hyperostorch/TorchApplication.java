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
    private final Executor worker = Executors.newSingleThreadExecutor();
    private final Set<Runnable> serviceObservers = new LinkedHashSet<>();
    private XposedService service;

    @Override
    public void onCreate() {
        super.onCreate();
        Handler main = new Handler(Looper.getMainLooper());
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

    private void setService(XposedService value) {
        service = value;
        for (Runnable observer : serviceObservers) {
            observer.run();
        }
    }
}
