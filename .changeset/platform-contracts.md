---
title: Propagate runNow task exceptions to Swift
change: patch
description: Swift callers can catch exceptions from supplied tasks instead of terminating the app.
---

The generated Swift method reports a bridged exception. It may wrap the original Swift error. Android consumers continue to need compile SDK 36 or higher and minSdk 30 or higher.
