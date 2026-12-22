package task

import (
	"context"
	"fmt"
	"sync"
	"sync/atomic"
	"time"
)

type Status string

const (
	StatusQueued    Status = "QUEUED"
	StatusRunning   Status = "RUNNING"
	StatusCompleted Status = "COMPLETED"
	StatusFailed    Status = "FAILED"
)

type ProgressBarType string

const (
	ProgressDeterminate   ProgressBarType = "DETERMINATE"
	ProgressIndeterminate ProgressBarType = "INDETERMINATE"
)

// BackgroundTask mirrors Java's util/backgroundtask/BackgroundTask.kt & BackgroundTaskDTO.kt.
type BackgroundTask struct {
	ID              string          `json:"id"`
	Title           string          `json:"title"`
	Status          Status          `json:"status"`
	ProgressBarType ProgressBarType `json:"barType"`
	Current         int64           `json:"current"`
	Max             int64           `json:"max"`
	StatusText      string          `json:"statusText"`
	StartedAt       int64           `json:"startedAt"`
	FinishedAt      int64           `json:"finishedAt,omitempty"`
}

// Manager mirrors Java's util/backgroundtask/BackgroundTaskManager.kt with live SSE subscriber fan-out.
type Manager struct {
	seq   atomic.Int64
	mu    sync.RWMutex
	tasks map[string]*BackgroundTask
	subs  map[chan []BackgroundTask]struct{}
}

func NewManager() *Manager {
	return &Manager{
		tasks: make(map[string]*BackgroundTask),
		subs:  make(map[chan []BackgroundTask]struct{}),
	}
}

func (m *Manager) Submit(ctx context.Context, title string, fn func(ctx context.Context, update func(cur, max int64, statusText string)) error) string {
	id := fmt.Sprintf("task-%d", m.seq.Add(1))
	t := &BackgroundTask{
		ID:              id,
		Title:           title,
		Status:          StatusQueued,
		ProgressBarType: ProgressIndeterminate,
		StartedAt:       time.Now().UnixMilli(),
	}
	m.mu.Lock()
	m.tasks[id] = t
	m.mu.Unlock()
	m.broadcast()

	go func() {
		m.update(id, func(bt *BackgroundTask) {
			bt.Status = StatusRunning
		})
		err := fn(ctx, func(cur, max int64, statusText string) {
			m.update(id, func(bt *BackgroundTask) {
				bt.Current = cur
				bt.Max = max
				bt.StatusText = statusText
				if max > 0 {
					bt.ProgressBarType = ProgressDeterminate
				}
			})
		})
		m.update(id, func(bt *BackgroundTask) {
			bt.FinishedAt = time.Now().UnixMilli()
			if err != nil {
				bt.Status = StatusFailed
				bt.StatusText = err.Error()
			} else {
				bt.Status = StatusCompleted
			}
		})
	}()
	return id
}

func (m *Manager) update(id string, mut func(*BackgroundTask)) {
	m.mu.Lock()
	if bt, ok := m.tasks[id]; ok {
		mut(bt)
	}
	m.mu.Unlock()
	m.broadcast()
}

func (m *Manager) Snapshot() []BackgroundTask {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]BackgroundTask, 0, len(m.tasks))
	for _, t := range m.tasks {
		out = append(out, *t)
	}
	return out
}

func (m *Manager) Subscribe() (<-chan []BackgroundTask, func()) {
	ch := make(chan []BackgroundTask, 16)
	m.mu.Lock()
	m.subs[ch] = struct{}{}
	m.mu.Unlock()
	return ch, func() {
		m.mu.Lock()
		delete(m.subs, ch)
		close(ch)
		m.mu.Unlock()
	}
}

func (m *Manager) broadcast() {
	snap := m.Snapshot()
	m.mu.RLock()
	defer m.mu.RUnlock()
	for ch := range m.subs {
		select {
		case ch <- snap:
		default:
		}
	}
}
