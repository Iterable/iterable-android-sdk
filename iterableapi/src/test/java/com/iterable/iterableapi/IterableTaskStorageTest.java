package com.iterable.iterableapi;

import android.content.ContentValues;
import android.database.sqlite.SQLiteCursor;
import android.database.sqlite.SQLiteDatabase;

import com.iterable.iterableapi.unit.TestRunner;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.util.ReflectionHelpers;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(TestRunner.class)
public class IterableTaskStorageTest extends BaseTest {
    private IterableTaskStorage storage;

    @Before
    public void setUp() {
        ReflectionHelpers.setStaticField(
                IterableTaskStorage.class,
                "sharedInstance",
                null
        );
        storage = IterableTaskStorage.sharedInstance(getContext());
        storage.deleteAllTasks();
    }

    @After
    public void tearDown() {
        storage.deleteAllTasks();
        ReflectionHelpers.setStaticField(
                IterableTaskStorage.class,
                "sharedInstance",
                null
        );
    }

    @Test
    public void equalScheduledTimesUseInsertionOrderAndClaimedTasksAreSkipped() {
        assertFalse(storage.hasPendingTasks());

        String firstId = storage.createTask("first", IterableTaskType.API, "{}");
        String secondId = storage.createTask("second", IterableTaskType.API, "{}");
        assertNotNull(firstId);
        assertNotNull(secondId);
        assertTrue(storage.hasPendingTasks());

        SQLiteDatabase database = ReflectionHelpers.getField(storage, "database");
        ContentValues scheduled = new ContentValues();
        scheduled.put(IterableTaskStorage.SCHEDULED_AT, 1000L);
        database.update(
                IterableTaskStorage.ITERABLE_TASK_TABLE_NAME,
                scheduled,
                null,
                null
        );

        assertEquals(firstId, storage.getNextScheduledTask().id);
        assertTrue(storage.markTaskProcessingIfAvailable(firstId));
        assertFalse(storage.markTaskProcessingIfAvailable(firstId));
        assertEquals(secondId, storage.getNextScheduledTask().id);

        assertTrue(storage.updateIsProcessing(firstId, false));
        assertEquals(firstId, storage.getNextScheduledTask().id);
    }

    @Test
    public void deleteAllTasksKeepsOnlyTheIdsOfClaimedTasks() {
        String claimedId = storage.createTask("claimed", IterableTaskType.API, "{}");
        String unclaimedId = storage.createTask("unclaimed", IterableTaskType.API, "{}");
        assertTrue(storage.markTaskProcessingIfAvailable(claimedId));

        storage.deleteAllTasks();

        assertTrue(storage.isCreatedInThisProcess(claimedId));
        assertFalse(storage.isCreatedInThisProcess(unclaimedId));
    }

    @Test
    public void deleteAllTasksKeepsAnIdWhoseRowIsStillBeingInserted() {
        Set<String> ids = ReflectionHelpers.getField(storage, "taskIdsCreatedInThisProcess");
        ids.add("being-inserted");

        storage.deleteAllTasks();

        assertTrue(storage.isCreatedInThisProcess("being-inserted"));
    }

    @Test
    public void claimBetweenTheQueryAndTheDeleteNeverLosesTheClaimedId() throws Exception {
        String id = storage.createTask("task", IterableTaskType.API, "{}");
        SQLiteDatabase original = ReflectionHelpers.getField(storage, "database");
        AtomicReference<Runnable> onCursorClose = new AtomicReference<>();
        SQLiteDatabase hooked = SQLiteDatabase.openDatabase(original.getPath(),
                (db, driver, editTable, query) -> new SQLiteCursor(driver, editTable, query) {
                    @Override
                    public void close() {
                        super.close();
                        Runnable hook = onCursorClose.getAndSet(null);
                        if (hook != null) {
                            hook.run();
                        }
                    }
                }, SQLiteDatabase.OPEN_READWRITE);
        ReflectionHelpers.setField(storage, "database", hooked);
        AtomicBoolean claimed = new AtomicBoolean();
        Thread runner = new Thread(() -> claimed.set(storage.markTaskProcessingIfAvailable(id)));
        onCursorClose.set(() -> {
            runner.start();
            awaitFinishedOrWaitingForConnection(runner);
        });
        try {
            storage.deleteAllTasks();
            runner.join(TimeUnit.SECONDS.toMillis(5));
        } finally {
            ReflectionHelpers.setField(storage, "database", original);
            hooked.close();
        }

        assertNull(onCursorClose.get());
        assertFalse(runner.isAlive());
        assertEquals(claimed.get(), storage.isCreatedInThisProcess(id));
    }

    private static void awaitFinishedOrWaitingForConnection(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.TERMINATED) {
                return;
            }
            if (state != Thread.State.RUNNABLE && state != Thread.State.NEW) {
                for (StackTraceElement frame : thread.getStackTrace()) {
                    if (frame.getClassName().equals("android.database.sqlite.SQLiteConnectionPool")
                            && frame.getMethodName().contains("waitForConnection")) {
                        return;
                    }
                }
            }
            Thread.yield();
        }
        throw new AssertionError("runner neither finished nor waited for a database connection");
    }

    @Test
    public void nullTaskIdIsIgnored() {
        assertTrue(storage.deleteTask(null));
        assertFalse(storage.isCreatedInThisProcess(null));
    }
}
