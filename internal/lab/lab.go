package lab

import (
	"hash/fnv"
	"sync"
)

// Experiment mirrors Java's util/lab/Experiment.java.
type Experiment struct {
	ID          string `json:"id"`
	Groups      []int  `json:"groups"`
	Title       string `json:"title"`
	Description string `json:"description"`
}

// ExperimentRecord mirrors Java's ExperimentRecordDTO.java.
type ExperimentRecord struct {
	ID          string `json:"id"`
	Title       string `json:"title"`
	Description string `json:"description"`
	Activated   bool   `json:"activated"`
	Override    *bool  `json:"override,omitempty"`
}

// DefaultExperiments mirrors Java's util/lab/Experiments.java.
var DefaultExperiments = []Experiment{
	{
		ID:          "sqlite_vacuum",
		Groups:      []int{0, 1, 2, 3, 4},
		Title:       "SQLite Vacuum",
		Description: "Periodically run SQLite VACUUM to reclaim unused space",
	},
	{
		ID:          "win32_empty_working_set",
		Groups:      []int{1, 3},
		Title:       "Win32 Empty Working Set",
		Description: "Periodically trim process working set on Windows",
	},
}

// Laboratory mirrors Java's util/lab/Laboratory.java.
type Laboratory struct {
	mu          sync.RWMutex
	enabled     bool
	group       int
	experiments []Experiment
	overrides   map[string]*bool
}

func NewLaboratory(installationID string, enabled bool) *Laboratory {
	h := fnv.New32a()
	_, _ = h.Write([]byte(installationID))
	group := int(h.Sum32() % 5)
	exps := make([]Experiment, len(DefaultExperiments))
	copy(exps, DefaultExperiments)
	return &Laboratory{
		enabled:     enabled,
		group:       group,
		experiments: exps,
		overrides:   make(map[string]*bool),
	}
}

func (l *Laboratory) Enabled() bool {
	l.mu.RLock()
	defer l.mu.RUnlock()
	return l.enabled
}

func (l *Laboratory) SetEnabled(v bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.enabled = v
}

func (l *Laboratory) Group() int {
	l.mu.RLock()
	defer l.mu.RUnlock()
	return l.group
}

func (l *Laboratory) SetOverride(id string, v *bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if v == nil {
		delete(l.overrides, id)
		return
	}
	cp := *v
	l.overrides[id] = &cp
}

func (l *Laboratory) IsActivated(id string) bool {
	l.mu.RLock()
	defer l.mu.RUnlock()
	if !l.enabled {
		return false
	}
	if ov, ok := l.overrides[id]; ok && ov != nil {
		return *ov
	}
	for _, exp := range l.experiments {
		if exp.ID == id {
			for _, g := range exp.Groups {
				if g == l.group {
					return true
				}
			}
			return false
		}
	}
	return false
}

func (l *Laboratory) ListRecords() []ExperimentRecord {
	l.mu.RLock()
	defer l.mu.RUnlock()
	out := make([]ExperimentRecord, 0, len(l.experiments))
	for _, exp := range l.experiments {
		act := false
		var ov *bool
		if l.enabled {
			if o, ok := l.overrides[exp.ID]; ok && o != nil {
				cp := *o
				ov = &cp
				act = cp
			} else {
				for _, g := range exp.Groups {
					if g == l.group {
						act = true
						break
					}
				}
			}
		}
		out = append(out, ExperimentRecord{
			ID:          exp.ID,
			Title:       exp.Title,
			Description: exp.Description,
			Activated:   act,
			Override:    ov,
		})
	}
	return out
}
