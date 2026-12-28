package com.tcrm.admin.link.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tcrm.admin.kol.api.KolApi;
import com.tcrm.admin.kol.api.KolRefDTO;
import com.tcrm.admin.product.api.KolItemApi;
import com.tcrm.admin.product.api.KolItemLinkDTO;
import com.tcrm.admin.shared.DistributedLocks;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class LinkIndexServiceTest {
  private final KolItemApi items = mock(KolItemApi.class);
  private final KolApi kols = mock(KolApi.class);
  private final LinkIndexStore store = mock(LinkIndexStore.class);
  private final DistributedLocks locks = mock(DistributedLocks.class);
  private final LinkIndexService service = new LinkIndexService(items, kols, store, locks);

  private static final KolRefDTO ALICE = new KolRefDTO(10L, "KOL0001", "Alice", true, null);
  private static final KolRefDTO BOB = new KolRefDTO(11L, "KOL0002", "Bob", false, null);

  @BeforeEach
  void locksRunInline() throws InterruptedException {
    when(locks.run(anyString(), anyLong(), anyLong(), any(Runnable.class)))
        .thenAnswer(
            invocation -> {
              invocation.getArgument(3, Runnable.class).run();
              return true;
            });
    when(items.listItemIdsByKolProduct(anyLong(), anyLong())).thenReturn(List.of());
    when(items.listItemIdsByKol(anyLong())).thenReturn(List.of());
    when(items.filterCurrentItemIds(anyCollection())).thenReturn(Set.of());
    when(store.listItemFields(anyString())).thenReturn(List.of());
    when(store.deleteStagingKeys()).thenReturn(0);
  }

  private static KolItemLinkDTO link(long id, long kolId, String code, String item) {
    return new KolItemLinkDTO(id, kolId, 20L, code, "name", 1L, item, true, true);
  }

  @SuppressWarnings("unchecked")
  private Map<String, String> fieldsWritten(String kolCode) {
    ArgumentCaptor<Map<String, String>> fields = ArgumentCaptor.forClass(Map.class);
    verify(store).putAll(eq(kolCode), fields.capture());
    return fields.getValue();
  }

  @SuppressWarnings("unchecked")
  private Map<String, String> replacedFields(String kolCode) {
    ArgumentCaptor<Map<String, String>> fields = ArgumentCaptor.forClass(Map.class);
    verify(store).replace(eq(kolCode), fields.capture());
    return fields.getValue();
  }

  @SuppressWarnings("unchecked")
  private Map<String, String> itemFieldsWritten() {
    ArgumentCaptor<Map<String, String>> fields = ArgumentCaptor.forClass(Map.class);
    verify(store).putItemFields(fields.capture());
    return fields.getValue();
  }

  @Test
  void shouldWriteBothHashes_whenMappingIsCurrent() {
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    when(items.getCurrentLink(10L, 20L)).thenReturn(link(5L, 10L, "P000001", "9002"));

    assertThat(service.refreshMapping(10L, 20L)).isEqualTo(1);

    assertThat(fieldsWritten("KOL0001").get("P000001"))
        .contains("\"kolItemId\":\"5\"")
        .contains("itemID=9002")
        .contains("\"status\":1");
    assertThat(itemFieldsWritten().get("9002")).isEqualTo(fieldsWritten("KOL0001").get("P000001"));
    verify(store, never()).removeItemFields(anyCollection());
  }

  @Test
  void shouldDropStaleItemField_whenMappingWasReplaced() {
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    when(items.getCurrentLink(10L, 20L)).thenReturn(link(6L, 10L, "P000001", "9003"));
    when(items.listItemIdsByKolProduct(10L, 20L)).thenReturn(List.of("9002", "9003"));

    assertThat(service.refreshMapping(10L, 20L)).isEqualTo(1);

    verify(store).removeItemFields(List.of("9002"));
    assertThat(itemFieldsWritten()).containsOnlyKeys("9003");
  }

  @Test
  void shouldDeleteBothHashes_whenMappingNoLongerCurrent() {
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    when(items.getProductCode(20L)).thenReturn("P000001");
    when(items.listItemIdsByKolProduct(10L, 20L)).thenReturn(List.of("9002"));

    assertThat(service.refreshMapping(10L, 20L)).isZero();

    verify(store).remove("KOL0001", "P000001");
    verify(store).removeItemFields(List.of("9002"));
    verify(store, never()).putAll(anyString(), anyMap());
    verify(store, never()).putItemFields(anyMap());
  }

  @Test
  void shouldIgnoreMapping_whenKolOrProductUnknown() {
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    assertThat(service.refreshMapping(10L, 20L)).isZero();
    assertThat(service.refreshMapping(99L, 20L)).isZero();
    verify(store, never()).remove(anyString(), anyString());
  }

  @Test
  void shouldRewriteAllKolFieldsWithStatusZero_whenKolDisabled() {
    when(kols.listByIds(List.of(11L))).thenReturn(List.of(BOB));
    when(items.listCurrentLinksByKol(11L))
        .thenReturn(List.of(link(1L, 11L, "P1", "91"), link(2L, 11L, "P2", "92")));

    assertThat(service.refreshKol(11L)).isEqualTo(2);

    Map<String, String> fields = replacedFields("KOL0002");
    assertThat(fields).containsOnlyKeys("P1", "P2");
    assertThat(fields.values()).allSatisfy(v -> assertThat(v).contains("\"status\":0"));
    assertThat(itemFieldsWritten()).containsOnlyKeys("91", "92");
  }

  @Test
  void shouldDropItemHistoryAndRewriteCurrent_whenRefreshingKol() {
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    when(items.listCurrentLinksByKol(10L)).thenReturn(List.of(link(5L, 10L, "P1", "9002")));
    when(items.listItemIdsByKol(10L)).thenReturn(List.of("9001", "9002", "9003"));

    service.refreshKol(10L);

    verify(store).removeItemFields(List.of("9001", "9002", "9003"));
    verify(store, never()).putAll(anyString(), anyMap());
    assertThat(replacedFields("KOL0001")).containsOnlyKeys("P1");
    assertThat(itemFieldsWritten()).containsOnlyKeys("9002");
  }

  @Test
  void shouldRemoveOldProductFieldFromHash_whenAllMappingsClosedOnRefresh() {
    InMemoryLinkIndexStore memory = new InMemoryLinkIndexStore();
    LinkIndexService live = new LinkIndexService(items, kols, memory, locks);
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    when(items.listCurrentLinksByKol(10L))
        .thenReturn(List.of(link(1L, 10L, "P1", "91"), link(2L, 10L, "P2", "92")))
        .thenReturn(List.of(link(2L, 10L, "P2", "92")))
        .thenReturn(List.of());
    when(items.listItemIdsByKol(10L)).thenReturn(List.of("91", "92"));

    live.refreshKol(10L);
    assertThat(memory.linkHashes.get("KOL0001")).containsOnlyKeys("P1", "P2");

    live.refreshKol(10L);
    assertThat(memory.linkHashes.get("KOL0001")).containsOnlyKeys("P2");
    assertThat(memory.itemHash).containsOnlyKeys("92");

    assertThat(live.refreshKol(10L)).isZero();
    assertThat(memory.linkHashes).doesNotContainKey("KOL0001");
    assertThat(memory.itemHash).isEmpty();
  }

  @Test
  void shouldDeleteLinkHashAndItemFields_whenKolSoftDeletedOnRefresh() {
    when(kols.listByIds(List.of(10L))).thenReturn(List.of());
    when(kols.listByIdsIncludingDeleted(List.of(10L))).thenReturn(List.of(ALICE));
    when(items.listItemIdsByKol(10L)).thenReturn(List.of("91", "92"));

    assertThat(service.refreshKol(10L)).isZero();

    verify(store).removeItemFields(List.of("91", "92"));
    verify(store).replace("KOL0001", Map.of());
    verify(store, never()).putAll(anyString(), anyMap());
    verify(store, never()).putItemFields(anyMap());
  }

  @Test
  void shouldRemoveItemHistoryFields_whenKolUnknownWithHistory() {
    when(kols.listByIds(List.of(99L))).thenReturn(List.of());
    when(kols.listByIdsIncludingDeleted(List.of(99L))).thenReturn(List.of());
    when(items.listItemIdsByKol(99L)).thenReturn(List.of("77"));

    assertThat(service.refreshKol(99L)).isZero();

    verify(store).removeItemFields(List.of("77"));
    verify(store, never()).replace(anyString(), anyMap());
  }

  @Test
  void shouldSkipKol_whenKolUnknown() {
    assertThat(service.refreshKol(99L)).isZero();
    verifyNoInteractions(store);
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldReplaceEveryKolAndDropOrphans_whenRebuilding() throws InterruptedException {
    when(kols.listAll()).thenReturn(List.of(ALICE, BOB));
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    when(kols.listByIds(List.of(11L))).thenReturn(List.of(BOB));
    when(items.listCurrentLinksByKol(10L))
        .thenReturn(List.of(link(1L, 10L, "P1", "91"), link(2L, 10L, "P2", "92")));
    when(items.listCurrentLinksByKol(11L)).thenReturn(List.of());
    when(store.listIndexedKolCodes()).thenReturn(Set.of("KOL0001", "KOL0404"));
    when(store.deleteStagingKeys()).thenReturn(1);

    LinkIndexService.RebuildResult result = service.rebuildAll();

    verify(locks).run(eq("link:index:kol:10"), eq(120L), eq(-1L), any(Runnable.class));
    ArgumentCaptor<Map<String, String>> alice = ArgumentCaptor.forClass(Map.class);
    verify(store).replace(eq("KOL0001"), alice.capture());
    assertThat(alice.getValue()).containsOnlyKeys("P1", "P2");
    verify(store).replace("KOL0002", Map.of());
    verify(store).delete("KOL0404");
    verify(store, never()).delete("KOL0001");
    assertThat(result.kols()).isEqualTo(2);
    assertThat(result.fields()).isEqualTo(2);
    assertThat(result.orphanKeys()).isEqualTo(1);
    assertThat(result.itemFields()).isEqualTo(2);
    assertThat(result.orphanItemFields()).isZero();
  }

  @Test
  void shouldDeleteOrphanItemFields_afterRecheckingTheDatabase() {
    when(kols.listAll()).thenReturn(List.of(ALICE));
    when(kols.listByIds(List.of(10L))).thenReturn(List.of(ALICE));
    when(items.listCurrentLinksByKol(10L)).thenReturn(List.of(link(1L, 10L, "P1", "91")));
    // Buckets sweep in order 00..99: bucket "00" first, bucket "91" later.
    when(store.listItemFields("00")).thenReturn(List.of("100", "200"));
    when(store.listItemFields("91")).thenReturn(List.of("91", "1901", "2991"));
    // 1901 gained a current mapping while the rebuild ran; 2991, 100 and 200 are real orphans.
    when(items.filterCurrentItemIds(anyCollection()))
        .thenReturn(Set.of())
        .thenReturn(Set.of("1901"));

    LinkIndexService.RebuildResult result = service.rebuildAll();

    verify(store).removeItemFields(List.of("100", "200"));
    verify(store).removeItemFields(List.of("2991"));
    assertThat(result.itemFields()).isEqualTo(1);
    assertThat(result.orphanItemFields()).isEqualTo(3);
  }

  @Test
  void shouldDeleteKey_whenKolDisappearsBeforeRebuildWrites() {
    when(kols.listAll()).thenReturn(List.of(ALICE));
    when(kols.listByIds(List.of(10L))).thenReturn(List.of());
    when(store.listIndexedKolCodes()).thenReturn(Set.of());

    service.rebuildAll();

    verify(store).delete("KOL0001");
    verify(store, never()).replace(anyString(), anyMap());
  }

  @Test
  void shouldFailRebuild_whenKolLockIsBusy() throws InterruptedException {
    when(kols.listAll()).thenReturn(List.of(ALICE));
    when(locks.run(anyString(), anyLong(), anyLong(), any(Runnable.class))).thenReturn(false);

    assertThatThrownBy(service::rebuildAll).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldRestoreInterrupt_whenRebuildIsInterrupted() throws InterruptedException {
    when(kols.listAll()).thenReturn(List.of(ALICE));
    when(locks.run(anyString(), anyLong(), anyLong(), any(Runnable.class)))
        .thenThrow(new InterruptedException("stop"));

    assertThatThrownBy(service::rebuildAll).isInstanceOf(IllegalStateException.class);
    assertThat(Thread.currentThread().isInterrupted()).isTrue();
    Thread.interrupted();
  }

  /** In-memory subset of the Redis hashes to prove full replacement semantics of refreshKol. */
  private static final class InMemoryLinkIndexStore extends LinkIndexStore {
    final Map<String, Map<String, String>> linkHashes = new java.util.HashMap<>();
    final Map<String, String> itemHash = new java.util.HashMap<>();

    InMemoryLinkIndexStore() {
      super(null);
    }

    @Override
    public void putAll(String kolCode, Map<String, String> fields) {
      linkHashes.computeIfAbsent(kolCode, k -> new java.util.HashMap<>()).putAll(fields);
    }

    @Override
    public void replace(String kolCode, Map<String, String> fields) {
      if (fields.isEmpty()) {
        linkHashes.remove(kolCode);
      } else {
        linkHashes.put(kolCode, new java.util.HashMap<>(fields));
      }
    }

    @Override
    public void putItemFields(Map<String, String> itemFields) {
      itemHash.putAll(itemFields);
    }

    @Override
    public void removeItemFields(java.util.Collection<String> weidianItemIds) {
      for (String id : weidianItemIds) {
        itemHash.remove(id);
      }
    }
  }
}
