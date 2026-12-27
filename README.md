# <span style="color:hsl(3,80%,58%)">Learning ShedLock</span>

<a id="table-of-contents"></a>
## <span style="color:hsl(141,80%,58%)"><a name="h-00-table-of-contents"><img src="images/icons/heading/README/00-table-of-contents.svg" height="36" align="middle" alt="Table of contents"></a></span>

1. ⏰ [Why distributed locking?](#why-distributed-locking)
2. 🔒 [How does ShedLock work?](#how-shedlock-works)
3. ⏳ [How long is a lock held?](#lock-durations)
    - 3.1 [lockAtMostFor and lockAtLeastFor](#lock-durations-two)
    - 3.2 [Cron or fixed rate](#lock-durations-fixed-rate)
    - 3.3 [Whose clock counts](#lock-durations-clock)
4. 💥 [What can go wrong?](#failures)
    - 4.1 [The node dies](#failures-node-dies)
    - 4.2 [The job outlives its lock](#failures-outlives)
    - 4.3 [Keeping the lock during a long job](#failures-keep-alive)
    - 4.4 [Other surprises](#failures-other)
5. 🧩 [The four jobs in this project](#jobs)
6. 🌱 [What does Spring do around a job?](#spring)
7. 📈 [How do you see what the locks are doing?](#observability)
8. 🚀 [Quick Start](#quick-start)
9. 🧪 [What do the tests prove?](#running-tests)
10. 🔬 [Internals: ShedLock 7.11](#shedlock-internals)
11. 🧰 [Stack](#stack)

This project runs scheduled jobs in a Spring Boot application that is started more than once, and uses **ShedLock** with PostgreSQL so that each run happens on one instance only.

<a id="why-distributed-locking"></a>
## <span style="color:hsl(56,80%,50%)">1. ⏰ <a name="h-01-why-distributed-locking"><img src="images/icons/heading/README/01-why-distributed-locking.svg" height="36" align="middle" alt="Why distributed locking?"></a></span>

`@Scheduled` knows only its own JVM. Start a service three times and every nightly report is created three times, because each instance (here called a **node**) fires the job on its own.

The nodes have to agree on who does the work, and for that they need something they all share. The usual answer is a **distributed lock**: a node asks for a named lock first, and only the node that gets it does the work.

![Distributed lock: the problem and the solution](image/distributed-lock-problem-solution.png)

The picture shows the general idea, in which the other nodes may wait for their turn. A scheduled job doesn't need that. If another node is already doing this run, there is nothing left to wait for, so **ShedLock never waits: the other nodes skip the run**. It is a lock for schedulers, not a queue or a general mutex.

ShedLock also needs no lock server. It keeps its locks in a store you already have: a database table here, or Redis, MongoDB, ZooKeeper and others.

<a id="how-shedlock-works"></a>
## <span style="color:hsl(193,80%,58%)">2. 🔒 <a name="h-02-how-does-shedlock-work"><img src="images/icons/heading/README/02-how-does-shedlock-work.svg" height="36" align="middle" alt="How does ShedLock work?"></a></span>

A lock is one row in the table `shedlock`, found by the name of the job:

```sql
CREATE TABLE shedlock (
    name       VARCHAR(64)  NOT NULL,   -- the lock, one per job
    lock_until TIMESTAMP(3) NOT NULL,   -- locked until this moment
    locked_at  TIMESTAMP(3) NOT NULL,   -- when it was taken
    locked_by  VARCHAR(255) NOT NULL,   -- host name of the node that took it
    CONSTRAINT pk_shedlock PRIMARY KEY (name)
);
```

There is no "locked" column. **The lock is free when `lock_until` is in the past.** So taking the lock means moving `lock_until` into the future, but only if it has passed. One statement does both (shortened):

```sql
UPDATE shedlock SET lock_until = now() + 30 seconds, locked_at = now(), locked_by = 'node-a'
WHERE name = 'reportScheduler' AND lock_until <= now()
```

If two nodes send it at the same moment, PostgreSQL lets one of them change the row and makes the other wait for that. The second one then finds `lock_until` in the future and changes nothing. The number of changed rows tells each node whether it won.

This is one run of the report job. It takes half a second, and its lock is set to at most 30 and at least 10 seconds:

<img src="images/diagrams/readme-01-how-does-shedlock-work.jpg" width="1000" alt="How does ShedLock work?">

Unlocking doesn't delete the row. It moves `lock_until` back, either to now or, as here, to the end of the minimum time.

The very first run has no row to update, so a node starts with `INSERT … ON CONFLICT (name) DO UPDATE …` with the same condition. After that it remembers that the row exists and uses the `UPDATE`. Every statement commits in its own transaction before the job starts, so the other nodes see the lock even if the job itself runs in a long transaction.

<a id="lock-durations"></a>
## <span style="color:hsl(168,80%,45%)">3. ⏳ <a name="h-03-how-long-is-a-lock-held"><img src="images/icons/heading/README/03-how-long-is-a-lock-held.svg" height="36" align="middle" alt="How long is a lock held?"></a></span>

<a id="lock-durations-two"></a>
### <span style="color:hsl(331,80%,58%)">3.1 lockAtMostFor and lockAtLeastFor</span>

Normally the lock is held while the job runs. The two durations cover the cases where that is too long or too short:

<img src="images/tables/README/lockatmostfor-and-lockatleastfor.webp" width="700" alt="Table: LockAtMostFor and lockAtLeastFor (lockAtMostFor, lockAtLeastFor)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: LockAtMostFor and lockAtLeastFor -->
| Setting | Question it answers | How to choose it |
|---|---|---|
| `lockAtMostFor` | When does the lock end if nobody unlocks it, because the node died? | Clearly longer than the longest normal run. This is also how long a dead node can block the job |
| `lockAtLeastFor` | How long does the lock stay after a very short run? | Longer than the clocks of your nodes differ, and shorter than the time between two runs |

</details>

`lockAtLeastFor` looks odd at first. Assume node B's clock is two seconds behind node A's. Node A runs the report at 12:00:00, needs half a second and unlocks. When B's clock reaches 12:00:00, the lock is free, and B creates the same report again. With `lockAtLeastFor = 10s` the lock is still there, and B skips.

Both can be left out of the annotation. Then the defaults from `@EnableSchedulerLock` apply.

<a id="lock-durations-fixed-rate"></a>
### <span style="color:hsl(108,80%,50%)">3.2 Cron or fixed rate</span>

A cron job fires at the same moment on every node, apart from small clock differences. A **fixed-rate** job counts from the start of its own node, so three nodes fire at three different moments of each minute, and a short lock would let all three run. To get about one run per period, set `lockAtLeastFor` **just below the period**.

Don't set it to the full period. The lock is taken a few milliseconds after the job fires, so it also ends a few milliseconds after the next firing is due. The node then finds its own lock and skips. The cleanup job here had this mistake (a 60-second rate with `lockAtLeastFor = 1m`); it now uses 50 seconds. Scaled down to 5 seconds on a single node, the old setting skipped 5 of 13 runs.

<a id="lock-durations-clock"></a>
### <span style="color:hsl(246,80%,65%)">3.3 Whose clock counts</span>

By default ShedLock compares `lock_until` with the clock of the node that asks. A node whose clock is 40 seconds ahead would see a valid 30-second lock as expired and take it. This project therefore uses the **database clock** for every comparison:

```java
JdbcTemplateLockProvider.Configuration.builder()
        .withJdbcTemplate(new JdbcTemplate(dataSource))
        .usingDbTime()
        .withTableName("shedlock")
        .build()
```

That settles whether a lock is still valid. It doesn't change when a job *fires*: each node still follows its own clock for that, which is why you need `lockAtLeastFor` as well.

With `usingDbTime()` the times in the table are UTC, stored in columns without a time zone. When you read them, say so: `lock_until AT TIME ZONE 'UTC'`. Otherwise the JDBC driver takes them for local time and every value is off by your UTC offset. `SchedulerController` shows the full query.

<a id="failures"></a>
## <span style="color:hsl(23,80%,58%)">4. 💥 <a name="h-04-what-can-go-wrong"><img src="images/icons/heading/README/04-what-can-go-wrong.svg" height="36" align="middle" alt="What can go wrong?"></a></span>

<a id="failures-node-dies"></a>
### <span style="color:hsl(161,80%,45%)">4.1 The node dies</span>

A killed process never unlocks. Its row keeps the `lock_until` it was given, the other nodes skip until that moment, and then one of them takes over. ShedLock doesn't repeat the interrupted run. The next run happens when the job fires again.

<a id="failures-outlives"></a>
### <span style="color:hsl(298,80%,62%)">4.2 The job outlives its lock</span>

`lockAtMostFor` doesn't stop a job. If the report needs 90 seconds and the lock ends after 30, node A keeps working without a lock:

<img src="images/diagrams/readme-02-the-job-outlives-its-lock.jpg" width="814" alt="The job outlives its lock">

Nothing warns either node. So ShedLock gives you "normally only one node", not "never two". **Write jobs so that a second run does no harm**, for example by marking each processed row.

<a id="failures-keep-alive"></a>
### <span style="color:hsl(76,80%,45%)">4.3 Keeping the lock during a long job</span>

If you can't predict how long a job takes, a long `lockAtMostFor` is a poor answer, because a dead node then blocks the job just as long. ShedLock offers two ways to renew the lock while the job runs.

**Automatically, with `KeepAliveLockProvider`.** It wraps the JDBC provider. A background thread moves `lock_until` forward each time half of `lockAtMostFor` has passed. If the node dies, the thread dies with it, and the lock ends at the last value it wrote. So `lockAtMostFor` no longer has to cover the longest run and can be short.

<img src="images/diagrams/readme-03-keeping-the-lock-during-a-long-job.jpg" width="1000" alt="Keeping the lock during a long job">

It needs a `lockAtMostFor` of at least 30 seconds. If a renewal comes too late, for instance after a long pause of the JVM, it only logs `Can't extend …`. The job isn't told and keeps running.

**By hand, with `LockExtender`.** The job itself asks for more time once it knows that it needs it:

```java
LockExtender.extendActiveLock(Duration.ofMinutes(10), Duration.ZERO);
```

The first value is the new `lockAtMostFor`, counted from this moment, and the second the new `lockAtLeastFor`. If the lock has already expired, the call throws an exception, so the job can stop.

Use one or the other. Under `KeepAliveLockProvider`, `LockExtender` throws an [`UnsupportedOperationException`][KeepAliveLockProvider].

<a id="failures-other"></a>
### <span style="color:hsl(201,80%,58%)">4.4 Other surprises</span>

- **Never delete rows from `shedlock` while the application runs.** A node that remembers the row goes straight to the `UPDATE`, finds nothing to change and skips the job as if it were locked. To free a lock by hand, set its `lock_until` to a time in the past.
- **Two nodes on one machine share the same `locked_by`,** because its default is the host name. That is harmless until a job outlives its lock: unlocking checks only `name` and `locked_by`, so the late node then releases the other node's lock. In Kubernetes each pod has its own host name. Elsewhere, set a unique value with `withLockedByValue(…)`.
- **The database is down.** At startup, Flyway fails and the application doesn't start. Later on, taking the lock fails with an exception, so that run is lost and logged, and the job tries again the next time it fires.

<a id="jobs"></a>
## <span style="color:hsl(213,80%,58%)">5. 🧩 <a name="h-05-the-four-jobs-in-this-project"><img src="images/icons/heading/README/05-the-four-jobs-in-this-project.svg" height="36" align="middle" alt="The four jobs in this project"></a></span>

Each job shows a different way to use the lock. The work itself is only a short `sleep`.

<img src="images/tables/README/the-four-jobs-in-this-project.webp" width="700" alt="Table: The four jobs in this project (ReportScheduler, CleanupScheduler, NotificationScheduler, CustomLockScheduler)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: The four jobs in this project -->
| Job | Fires | Lock at most / at least | What it shows |
|---|---|---|---|
| `ReportScheduler` | cron, every minute | 30 s / 10 s | the standard case, and where `LockExtender` goes |
| `CleanupScheduler` | every 60 s | 5 min / 50 s | a long job with `KeepAliveLockProvider` |
| `NotificationScheduler` | cron, every 2 minutes | 30 s / 10 s | the shortest form, and how to switch a job off |
| `CustomLockScheduler` | every 90 s | 1 min / 1 min | locking in code, without the annotation |

</details>

**The standard case** is one annotation next to `@Scheduled`. Names, times and durations come from `application.yml`:

```java
@LockProviderToUse("jdbcLockProvider")
@Scheduled(cron = "${shedlock.report.cron:0 */1 * * * *}")
@SchedulerLock(
        name = "${shedlock.report.lock-name:reportScheduler}",
        lockAtMostFor = "${shedlock.report.lock-at-most-for:30s}",
        lockAtLeastFor = "${shedlock.report.lock-at-least-for:10s}")
public void runReportGeneration() { … }
```

`@LockProviderToUse` picks the provider when there is more than one. The cleanup job names `keepAliveLockProvider` there.

`ReportScheduler` and `CleanupScheduler` share the base class `AbstractScheduler`, which checks the lock, measures the time and then calls the job's own `performTask()`.

**To switch off a cron job**, set its expression to `-`, for example `shedlock.notification.cron=-`. Spring then never registers it. A date in the far future doesn't work: Spring's cron has six fields and no year, so `59 59 23 31 12 ? 2099` stops the application at startup.

**Locking in code** is useful when the name or the duration is only known at run time:

```java
lockingTaskExecutor.executeWithLock(
        (LockingTaskExecutor.Task) this::executeBusinessLogic,
        new LockConfiguration(Instant.now(), "customLockScheduler", lockAtMostFor, lockAtLeastFor));
```

The executor takes the lock, runs the task and always unlocks. If the lock is taken, it does nothing.

<a id="spring"></a>
## <span style="color:hsl(45,80%,50%)">6. 🌱 <a name="h-06-what-does-spring-do-around-a-job"><img src="images/icons/heading/README/06-what-does-spring-do-around-a-job.svg" height="36" align="middle" alt="What does Spring do around a job?"></a></span>

`@EnableSchedulerLock` in `ShedlockConfig` puts a **proxy** around every bean that has a `@SchedulerLock` method. The scheduler calls the proxy, and the proxy takes the lock before it calls the method:

<p align="center">
  <img src="image/shedlock-method-proxy.png" alt="PROXY_METHOD: Spring scheduling hands a Runnable to the TaskScheduler, which calls the scheduled method through its AOP proxy, and the proxy runs it via executeIfNotLocked" width="700"/>
</p>

<p align="center"><sub>Diagram: <a href="https://github.com/lukas-krecan/ShedLock#modes-of-spring-integration">ShedLock — Modes of Spring integration</a>, Apache-2.0.</sub></p>

Four things follow from the proxy:

- **Every call from outside is locked,** not only the scheduler's. A controller that calls the method takes the same lock. If the lock is held, the method doesn't run and the caller gets `null`.
- **A call from inside the same class is not locked,** because it doesn't go through the proxy. Put `LockAssert.assertLocked()` at the start of the job. It turns this silent mistake into an exception.
- **With `@Transactional` on the same method, the lock must be outside,** so that the transaction commits before the lock is released. `@EnableSchedulerLock(order = …)` sets the order.
- **The proxy finds a `LockingTaskExecutorListener` bean by itself.** That is how the annotated jobs get their metrics (next section).

The proxy decides who runs a job, not which thread runs it. Spring Boot's default scheduler has a single thread, so one slow job would delay all the others. `SchedulingConfig` defines a `ThreadPoolTaskScheduler` with five threads instead.

<a id="observability"></a>
## <span style="color:hsl(338,80%,58%)">7. 📈 <a name="h-07-how-do-you-see-what-the-locks-are-doing"><img src="images/icons/heading/README/07-how-do-you-see-what-the-locks-are-doing.svg" height="36" align="middle" alt="How do you see what the locks are doing?"></a></span>

`MicrometerLockingTaskExecutorListener` counts what happens to each lock. All meters carry the tag `lock.name`:

<img src="images/tables/README/how-do-you-see-what-the-locks-are-doing.webp" width="700" alt="Table: How do you see what the locks are doing? (shedlock.lock.attempts, shedlock.lock.acquired, shedlock.lock.not.acquired, shedlock.execution.duration, shedlock.execution.active)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: How do you see what the locks are doing? -->
| Meter | Counts |
|---|---|
| `shedlock.lock.attempts` | how often this node asked for the lock |
| `shedlock.lock.acquired` | how often it got it |
| `shedlock.lock.not.acquired` | how often it skipped, because the lock was held |
| `shedlock.execution.duration` | how long the job ran |
| `shedlock.execution.active` | jobs running now |

</details>

A single number says little, because skipping is normal with several nodes. Two patterns matter: `acquired` standing still on **all** nodes means the job no longer runs, and a duration close to `lockAtMostFor` means the lock is about to become too short.

The table itself is visible at `/api/v1/schedulers/locks` and in `/actuator/info`. Both list every row, including locks that have already expired.

<a id="quick-start"></a>
## <span style="color:hsl(128,80%,45%)">8. 🚀 <a name="h-08-quick-start"><img src="images/icons/heading/README/08-quick-start.svg" height="36" align="middle" alt="Quick Start"></a></span>

```bash
docker compose up -d      # Prometheus, Grafana
mvn spring-boot:run
```

The database is the PostgreSQL 19 installed on the machine itself: `localhost:5432`, database `postgres`, user and password `admin`. All my projects share it, and the tables of this one are in the schema `shedlock`. On a new machine, [install PostgreSQL](https://www.postgresql.org/download/) and create the user with `sudo -u postgres psql -c "create role admin superuser login password 'admin'"`.

To see the lock at work, start a second node in another terminal:

```bash
mvn spring-boot:run -Dspring-boot.run.arguments=--server.port=8081
```

Every minute one node logs `Generating daily report` and the other one `Not executing 'reportScheduler'. It's locked.`

<img src="images/tables/README/quick-start.webp" width="700" alt="Table: Quick Start (http://localhost:8080/api/v1/schedulers, http://localhost:8080/api/v1/schedulers/locks, http://localhost:8080/actuator/info, http://localhost:8080/actuator/scheduledtasks, …)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: Quick Start -->
| URL | Shows |
|---|---|
| http://localhost:8080/api/v1/schedulers | the four jobs with their settings |
| http://localhost:8080/api/v1/schedulers/locks | the rows of the lock table |
| http://localhost:8080/actuator/info | the same rows, for monitoring |
| http://localhost:8080/actuator/scheduledtasks | what Spring has scheduled |
| http://localhost:8080/actuator/prometheus | the meters of section 7 |
| http://localhost:9091 | Prometheus, which reads the node on port 8080 |
| http://localhost:3001 | Grafana (admin/admin) |

</details>

`insomnia-collection.json` holds the same requests for Insomnia.

<a id="logs-in-splunk"></a>
### <span style="color:hsl(100,80%,45%)">Logs in Splunk</span>

The application writes its log to the console as text, and as JSON to `logs/learning-shedlock.log`. Splunk can collect this file and make it searchable. The code doesn't know about Splunk.

Splunk starts only when you accept its [General Terms](https://www.splunk.com/en_us/legal/splunk-general-terms.html). If you do, copy `.env.example` to `.env` and remove the `#` before the two settings. Then:

```bash
docker compose up -d splunk        # the first start takes a minute or two
docker compose rm -sfv splunk      # stop it and delete what it has collected
```

Open http://localhost:8000 (`admin` / `observability`), choose "Search & Reporting" and search for `index=services`. `index=services level=ERROR` shows only the errors.

Splunk reads the folder `logs` of this repo. Start the application in the main folder of the repo, or set `LOG_DIR`. All `learning-*` projects use port 8000 for Splunk, so run it for one project at a time. [learning-observability](https://github.com/himnay/learning-observability#9-logs-in-splunk) explains how it works, and how it is done in production.

<a id="running-tests"></a>
## <span style="color:hsl(318,80%,58%)">9. 🧪 <a name="h-09-what-do-the-tests-prove"><img src="images/icons/heading/README/09-what-do-the-tests-prove.svg" height="36" align="middle" alt="What do the tests prove?"></a></span>

```bash
mvn verify     # "mvn test" leaves out the *IT classes
```

A row in the lock table doesn't prove that only one node did the work. The main test, `OnlyOneNodeRunsTheJobIT`, therefore starts two application contexts as two nodes. They share only the database, and the test counts how often the job body really runs:

<img src="images/tables/README/what-do-the-tests-prove.webp" width="700" alt="Table: What do the tests prove? (both nodes fire at the same moment, 20 times, the second node fires after a short job has finished, a node takes the lock and never releases it, a job runs longer than lockAtMostFor)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: What do the tests prove? -->
| Situation | Expected |
|---|---|
| both nodes fire at the same moment, 20 times | one run each time |
| the second node fires after a short job has finished | a second run without `lockAtLeastFor`, none with it |
| a node takes the lock and never releases it | the other node is refused, then runs after `lockAtMostFor` |
| a job runs longer than `lockAtMostFor` | both nodes are inside the job at the same time |

</details>

The other tests cover the rest:

<img src="images/tables/README/the-other-tests-cover-the-rest.webp" width="700" alt="Table: What the other tests cover (HeldLockStopsJobIT, LockExtenderIT, ShedlockConfigTest, NotificationSchedulerLockAssertTest, NotificationSchedulerCronTest, ReportSchedulerIT, SchedulerControllerIT, …)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: What the other tests cover -->
| Test class | Checks |
|---|---|
| `HeldLockStopsJobIT` | none of the four jobs runs while its lock is held |
| `LockExtenderIT` | extending by hand, the automatic KeepAlive renewal, and that the two don't mix |
| `ShedlockConfigTest` | the settings in `application.yml`: the durations fit the fixed rates, cleanup uses KeepAlive, the meters exist |
| `NotificationSchedulerLockAssertTest` | a job called without its proxy refuses to run |
| `NotificationSchedulerCronTest` | `-` switches a cron job off |
| `ReportSchedulerIT` | all four jobs fire and lock, the metrics count, the table has only its primary key as index |
| `SchedulerControllerIT`, `ShedlockInfoContributorTest` | the REST and actuator output |

</details>

Testcontainers starts **one** PostgreSQL for all test classes (`AbstractPostgresIT`). With a container per class, JUnit would stop the database while the jobs of Spring's cached contexts still use it, and the JVM would hang at the end.

The integration tests run with `TZ=America/New_York`. In that zone, a mistake with the UTC times of section 3.3 makes an active lock look expired, so the tests fail. In UTC, as on the CI server, nobody would notice.

<a id="shedlock-internals"></a>
## <span style="color:hsl(270,70%,62%)">10. 🔬 <a name="h-10-internals-shedlock-7-11"><img src="images/icons/heading/README/10-internals-shedlock-7-11.svg" height="36" align="middle" alt="Internals: ShedLock 7.11"></a></span>

You don't need this section to use ShedLock. It shows which class does which part of the work described above, read from the 7.11.0 code (as of 2026).

<img src="images/diagrams/readme-04-internals-shedlock-7-11.jpg" width="608" alt="Internals: ShedLock 7.11">

- [`DefaultLockingTaskExecutor`][DefaultLockingTaskExecutor] is the centre: it takes the lock, runs the task and unlocks in a `finally` block. The proxy of section 6 creates one for each call. If the thread already holds the lock with this name, the task simply runs.
- [`StorageBasedLockProvider`][StorageBasedLockProvider] holds the logic "insert the row the first time, update it afterwards". Every kind of store uses it, and only the `StorageAccessor` below it differs.
- `SqlStatementsSource` has one subclass per database. `usingDbTime()` selects `PostgresSqlServerTimeStatementsSource`, in which "now" is `timezone('utc', CURRENT_TIMESTAMP)`.

<img src="images/tables/README/internals-shedlock-7-11.webp" width="700" alt="Table: Internals: ShedLock 7.11 (shedlock-core, shedlock-spring, shedlock-provider-jdbc-template, shedlock-sql-support, shedlock-micrometer)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: Internals: ShedLock 7.11 -->
| Module | Contains |
|---|---|
| `shedlock-core` | the executor, `LockAssert`, `LockExtender`, `KeepAliveLockProvider`, the insert-or-update logic |
| `shedlock-spring` | `@SchedulerLock`, `@EnableSchedulerLock` and the proxy |
| `shedlock-provider-jdbc-template` | the JDBC store, with each statement in its own transaction |
| `shedlock-sql-support` | the SQL for each database |
| `shedlock-micrometer` | the metrics listener |

</details>

If you look for design patterns, ShedLock and this project have clear examples:

<img src="images/tables/README/if-you-look-for-design-patterns-shedlock-and-this.webp" width="700" alt="Table: If you look for design patterns, ShedLock and this project have clear examples (Decorator, Strategy, Proxy, Observer, Template Method)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: If you look for design patterns, ShedLock and this project have clear examples -->
| Pattern | Where |
|---|---|
| Decorator | `KeepAliveLockProvider` adds renewal to another provider |
| Strategy | `LockProvider` and `SqlStatementsSource`: another store or database, the same jobs |
| Proxy | the locked job method |
| Observer | `LockingTaskExecutorListener`, used here for the metrics |
| Template Method | `StorageBasedLockProvider` in ShedLock, `AbstractScheduler` in this project |

</details>

**Why the table has no index on `lock_until`.** It looks like an obvious one to add, and migration `V2` did. But every statement finds its row by `name`, so the index was never used. It even did harm: `lock_until` changes with every lock and unlock, and PostgreSQL can only make a cheap in-page update (HOT, heap-only tuple) if no index covers a changed column. In a test with 500 updates on PostgreSQL 19, none were HOT with the index and all 500 without it. `V3` drops the index. `V2` stays, because Flyway checks that applied migrations never change.

<a id="stack"></a>
## <span style="color:hsl(278,80%,58%)">11. 🧰 <a name="h-11-stack"><img src="images/icons/heading/README/11-stack.svg" height="36" align="middle" alt="Stack"></a></span>

<img src="images/tables/README/stack.webp" width="700" alt="Table: Stack (Java, Spring Boot, ShedLock, Database, Monitoring, Tests)">

<details><summary>Table as text (to search, copy and use the links)</summary>

<!-- title: Stack -->
| Component | Version (as of 2026) |
|---|---|
| Java | 27 |
| Spring Boot | 4.1.2, via `super-pom` 1.2.2 |
| ShedLock | 7.11.0 with `JdbcTemplateLockProvider` |
| Database | PostgreSQL 19 in Docker Compose, 18 in the tests; schema by Flyway |
| Monitoring | Micrometer, Prometheus, Grafana |
| Tests | JUnit 6, Testcontainers 2, Awaitility |

</details>

[DefaultLockingTaskExecutor]: https://github.com/lukas-krecan/ShedLock/blob/shedlock-parent-7.11.0/shedlock-core/src/main/java/net/javacrumbs/shedlock/core/DefaultLockingTaskExecutor.java
[KeepAliveLockProvider]: https://github.com/lukas-krecan/ShedLock/blob/shedlock-parent-7.11.0/shedlock-core/src/main/java/net/javacrumbs/shedlock/support/KeepAliveLockProvider.java
[StorageBasedLockProvider]: https://github.com/lukas-krecan/ShedLock/blob/shedlock-parent-7.11.0/shedlock-core/src/main/java/net/javacrumbs/shedlock/support/StorageBasedLockProvider.java
