---
title: Validate WorkManager requests and track accepted UUIDs
change: patch
description: Android inspection excludes terminal work. Ephemeral work belongs to the submitting process and cleanup targets only expired UUIDs. Replacing periodic work starts a new cadence to isolate it from prior cancellation.
---
