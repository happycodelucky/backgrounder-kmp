---
title: Adopt appcontext for Android BackgroundTaskManager.shared
change: major
description: Replace BackgrounderInitializer with com.happycodelucky.appcontext:appcontext and lazily build BackgroundTaskManager.shared
---

`BackgroundTaskManager.shared` on Android now builds lazily on first access from `AppContext.application` (`com.happycodelucky.appcontext:appcontext`) instead of shipping an eager `androidx.startup` `BackgrounderInitializer`.

- **Removed `BackgrounderInitializer`:** Downstream apps share `appcontext`'s single `AppContextInitializer` across libraries. Apps that disable `InitializationProvider` can call `AppContext.install(application)` or `BackgroundTaskManager.configure(application)` in `Application.onCreate()`.
- **Lazy initialization unlocks custom `configure(...)` in `Application.onCreate()`:** Because `BackgroundTaskManager.shared` is no longer built eagerly before `Application.onCreate()`, calling `BackgroundTaskManager.configure(eventListener = ..., workManager = ...)` at the top of `onCreate()` works without colliding with a pre-created default instance.
- **Explicit `application` parameter preserved (now defaulted):** `BackgroundTaskManager.configure(application = AppContext.application, ...)` keeps the explicit `application: Application` parameter for callers that want to pass a specific `Application`.
