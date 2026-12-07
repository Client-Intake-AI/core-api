package com.clientintake.coreapi.conflicts

/**
 * Job type of the automatic conflict check (LLD §8.2), enqueued for each new submission. Its handler arrives with
 * PRI-25; until then the worker leaves these jobs pending, and they run once a handler is deployed.
 */
const val CONFLICT_CHECK_JOB = "conflict_check"
