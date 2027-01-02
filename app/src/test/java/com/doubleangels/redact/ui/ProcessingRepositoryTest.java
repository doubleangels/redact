package com.doubleangels.redact.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import android.app.Application;
import android.net.Uri;

import androidx.arch.core.executor.testing.InstantTaskExecutorRule;
import androidx.lifecycle.SavedStateHandle;

import com.doubleangels.redact.media.AppProcessingScope;
import com.doubleangels.redact.media.MediaItem;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.util.ArrayList;
import java.util.List;

/**
 * The jobs' state belongs to one repository per processing scope. Each screen lends it its saved
 * state while it shows, so results land where a recreated screen will look.
 */
@RunWith(RobolectricTestRunner.class)
public class ProcessingRepositoryTest {

    @Rule
    public InstantTaskExecutorRule instantTasks = new InstantTaskExecutorRule();

    private Application app;

    @Before
    public void setUp() {
        AppProcessingScope.resetForTests();
        app = RuntimeEnvironment.getApplication();
    }

    @After
    public void tearDown() {
        AppProcessingScope.resetForTests();
    }

    private static MediaItem item(int id) {
        return new MediaItem(Uri.parse("content://com.example/" + id), false, id + ".jpg");
    }

    private static List<MediaItem> items(int from, int to) {
        List<MediaItem> items = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            items.add(item(i));
        }
        return items;
    }

    @Test
    public void addedFiles_joinTheOnesThere_withoutRepeats() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        assertEquals(0, repository.addSelectedItems(items(1, 2)));
        assertEquals(0, repository.addSelectedItems(items(2, 3)));
        assertEquals(items(1, 3), repository.selectedItems().getValue());

        assertEquals(0, repository.addConvertSelectedItems(items(1, 2)));
        assertEquals(0, repository.addConvertSelectedItems(items(2, 3)));
        assertEquals(items(1, 3), repository.convertSelectedItems().getValue());
    }

    @Test
    public void addedFiles_stopAtWhatABatchTakes() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        repository.addSelectedItems(items(1, 98));
        assertEquals(3, repository.addSelectedItems(items(99, 103)));
        assertEquals(items(1, 100), repository.selectedItems().getValue());
        assertEquals(1, repository.addConvertSelectedItems(items(1, 101)));
    }

    @Test
    public void afterAFinishedJob_newFilesReplaceTheOnesThatAreDone() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        repository.setSelectedItems(items(1, 2));
        repository.setCleanProcessingState(MainViewModel.ProcessingState.COMPLETED);
        repository.addSelectedItems(items(3, 3));
        assertEquals(items(3, 3), repository.selectedItems().getValue());
        assertEquals(MainViewModel.ProcessingState.IDLE, repository.cleanProcessingState().getValue());

        repository.setConvertSelectedItems(items(1, 2));
        repository.setConvertProcessingState(MainViewModel.ProcessingState.COMPLETED);
        repository.addConvertSelectedItems(items(3, 3));
        assertEquals(items(3, 3), repository.convertSelectedItems().getValue());
        assertEquals(MainViewModel.ProcessingState.IDLE, repository.convertProcessingState().getValue());
    }

    @Test
    public void addingDuringAJob_isRefused() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        repository.setSelectedItems(items(1, 2));
        repository.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        assertEquals(0, repository.addSelectedItems(items(3, 3)));
        assertEquals(items(1, 2), repository.selectedItems().getValue());
    }

    /** Takes read access to {@code items} as a pick does, and returns what is still held. */
    private java.util.Set<Uri> held() {
        java.util.Set<Uri> held = new java.util.HashSet<>();
        app.getContentResolver().getPersistedUriPermissions().forEach(p -> held.add(p.getUri()));
        return held;
    }

    private void takeAccess(List<MediaItem> items) {
        for (MediaItem item : items) {
            app.getContentResolver().takePersistableUriPermission(
                    item.uri(), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
    }

    @Test
    public void undoAfterClear_bringsTheFilesBack_stillReadable() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        takeAccess(items(1, 2));
        repository.setSelectedItems(items(1, 2));
        List<MediaItem> cleared = repository.clearSelectedItems();
        assertEquals(0, repository.selectedItems().getValue().size());
        assertEquals(2, held().size());

        repository.undoClear(cleared);
        assertEquals(items(1, 2), repository.selectedItems().getValue());
        // The notice going afterwards must not take the access of files that are back.
        repository.forgetCleared(cleared);
        assertEquals(2, held().size());
    }

    @Test
    public void accessIsGivenUp_onceUndoIsGone() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        takeAccess(items(1, 2));
        repository.setConvertSelectedItems(items(1, 2));
        repository.forgetCleared(repository.clearConvertSelectedItems());
        assertEquals(0, held().size());
    }

    @Test
    public void anEarlierClearsNotice_leavesALaterClearAlone() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        takeAccess(items(1, 2));
        repository.setSelectedItems(items(1, 1));
        List<MediaItem> first = repository.clearSelectedItems();
        repository.setSelectedItems(items(2, 2));
        assertEquals("choosing other files ends the first undo", java.util.Set.of(item(2).uri()), held());
        List<MediaItem> second = repository.clearSelectedItems();
        repository.undoClear(first);
        repository.forgetCleared(first);
        assertEquals(0, repository.selectedItems().getValue().size());
        assertEquals(java.util.Set.of(item(2).uri()), held());
        repository.undoClear(second);
        assertEquals(items(2, 2), repository.selectedItems().getValue());
    }

    @Test
    public void clearingDuringAJob_orWithNothingThere_offersNoUndo() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        assertEquals(0, repository.clearSelectedItems().size());
        repository.setSelectedItems(items(1, 1));
        repository.setCleanProcessingState(MainViewModel.ProcessingState.PROCESSING);
        assertEquals(0, repository.clearSelectedItems().size());
        assertEquals(1, repository.selectedItems().getValue().size());
    }

    private static List<MediaItem> oneItem() {
        List<MediaItem> items = new ArrayList<>();
        items.add(new MediaItem(Uri.parse("content://com.example/1"), false, "a.jpg"));
        return items;
    }

    @Test
    public void oneRepositoryPerScope_sharedByEveryScreen() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        assertSame(repository, AppProcessingScope.get(app).repository());

        MainViewModel first = new MainViewModel(app);
        MainViewModel second = new MainViewModel(app);
        first.setSelectedItems(oneItem());
        assertEquals(1, second.getSelectedItems().getValue().size());
    }

    @Test
    public void aClearedScreen_stopsReceivingResults_aNewerOneKeepsThem() {
        ProcessingRepository repository = AppProcessingScope.get(app).repository();
        SavedStateHandle old = new SavedStateHandle();
        SavedStateHandle current = new SavedStateHandle();
        repository.attach(old);
        repository.attach(current);

        // The old screen is cleared after the new one appeared: the new one keeps saving.
        repository.detach(old);
        repository.setSelectedItems(oneItem());
        assertEquals(1, ((List<?>) current.get(ProcessingRepository.KEY_CLEAN_URIS)).size());
        assertNull(old.get(ProcessingRepository.KEY_CLEAN_URIS));

        // Once no screen shows, results are kept in memory but saved nowhere.
        repository.detach(current);
        repository.setSelectedItems(new ArrayList<>());
        assertEquals(1, ((List<?>) current.get(ProcessingRepository.KEY_CLEAN_URIS)).size());
        assertEquals(0, repository.selectedItems().getValue().size());
    }

    @Test
    public void onlyTheFirstScreen_restoresSavedState() {
        SavedStateHandle saved = new SavedStateHandle();
        ArrayList<String> uris = new ArrayList<>();
        uris.add("content://com.example/1");
        ArrayList<String> names = new ArrayList<>();
        names.add("a.jpg");
        ArrayList<Boolean> videos = new ArrayList<>();
        videos.add(false);
        saved.set(ProcessingRepository.KEY_CLEAN_URIS, uris);
        saved.set(ProcessingRepository.KEY_CLEAN_NAMES, names);
        saved.set(ProcessingRepository.KEY_CLEAN_VIDEOS, videos);

        MainViewModel first = new MainViewModel(app, saved);
        assertEquals(1, first.getSelectedItems().getValue().size());
        first.setSelectedItems(new ArrayList<>());

        // A later screen in the same process must not bring back older saved items.
        MainViewModel later = new MainViewModel(app, saved);
        assertEquals(0, later.getSelectedItems().getValue().size());
    }
}
