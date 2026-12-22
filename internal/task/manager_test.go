package task

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestBackgroundTaskManager(t *testing.T) {
	m := NewManager()
	ch, unsub := m.Subscribe()
	defer unsub()

	id1 := m.Submit(context.Background(), "sync", func(_ context.Context, update func(cur, max int64, statusText string)) error {
		update(1, 2, "halfway")
		update(2, 2, "done")
		return nil
	})
	id2 := m.Submit(context.Background(), "fail", func(_ context.Context, _ func(cur, max int64, statusText string)) error {
		return errors.New("boom")
	})

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		snap := m.Snapshot()
		done := 0
		for _, bt := range snap {
			if (bt.ID == id1 && bt.Status == StatusCompleted) || (bt.ID == id2 && bt.Status == StatusFailed) {
				done++
			}
		}
		if done == 2 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	select {
	case <-ch:
	default:
		t.Fatal("expected at least one SSE broadcast")
	}
	snap := m.Snapshot()
	if len(snap) != 2 {
		t.Fatalf("expected 2 tasks, got %d", len(snap))
	}
}
