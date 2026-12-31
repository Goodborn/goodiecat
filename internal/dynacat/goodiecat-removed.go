package dynacat

import (
	"context"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

// Links to removed containers.
//
// A bookmark or monitor tile that points at a container keeps showing after
// the container is deleted, because the config still has it. Goodiecat
// remembers which host ports each container publishes; once a container is
// gone (not just stopped) and nothing else publishes its ports, links to the
// server on those ports are hidden on every page. Ports Goodiecat never saw a
// container publish (a service running outside Docker, say) are left alone.
//
// The memory lives in .goodiecat-state.json next to the config file, so it
// survives restarts.

type goodiecatPortMemory struct {
	mu   sync.Mutex
	path string
	// container name -> host ports it published when last seen running
	Seen map[string][]int `json:"seen"`
	// host ports of containers that were removed
	Removed []int `json:"removed"`
}

var (
	portMemoriesMu sync.Mutex
	portMemories   = map[string]*goodiecatPortMemory{}
)

func (a *application) goodiecatPorts() *goodiecatPortMemory {
	path := filepath.Join(filepath.Dir(a.configPath), ".goodiecat-state.json")
	portMemoriesMu.Lock()
	defer portMemoriesMu.Unlock()
	if m, ok := portMemories[path]; ok {
		return m
	}
	m := &goodiecatPortMemory{path: path, Seen: map[string][]int{}}
	if data, err := os.ReadFile(path); err == nil {
		json.Unmarshal(data, m) //nolint:errcheck
		if m.Seen == nil {
			m.Seen = map[string][]int{}
		}
	}
	portMemories[path] = m
	return m
}

type dockerPortsJSON struct {
	Names []string `json:"Names"`
	State string   `json:"State"`
	Ports []struct {
		IP         string `json:"IP"`
		PublicPort int    `json:"PublicPort"`
	} `json:"Ports"`
}

// update takes the current container list and returns the removed ports.
func (m *goodiecatPortMemory) update(list []dockerPortsJSON) []int {
	m.mu.Lock()
	defer m.mu.Unlock()

	exists := map[string]bool{}
	alive := map[int]bool{}
	changed := false
	for _, c := range list {
		if len(c.Names) == 0 {
			continue
		}
		name := strings.TrimPrefix(c.Names[0], "/")
		exists[name] = true
		var ports []int
		for _, p := range c.Ports {
			if p.PublicPort > 0 && !strings.HasPrefix(p.IP, "127.") && p.IP != "::1" && !slices.Contains(ports, p.PublicPort) {
				ports = append(ports, p.PublicPort)
			}
		}
		slices.Sort(ports)
		// a stopped container lists no ports; keep what it had when running
		if len(ports) > 0 && !slices.Equal(m.Seen[name], ports) {
			m.Seen[name] = ports
			changed = true
		}
		for _, p := range m.Seen[name] {
			alive[p] = true
		}
	}

	removed := map[int]bool{}
	for _, p := range m.Removed {
		removed[p] = true
	}
	for name, ports := range m.Seen {
		if exists[name] {
			continue
		}
		for _, p := range ports {
			removed[p] = true
		}
		delete(m.Seen, name)
		changed = true
	}

	out := []int{}
	for p := range removed {
		// a new container took the port over
		if !alive[p] {
			out = append(out, p)
		}
	}
	slices.Sort(out)
	if !slices.Equal(out, m.Removed) {
		m.Removed = out
		changed = true
	}
	if changed {
		if data, err := json.Marshal(m); err == nil {
			os.WriteFile(m.path, data, 0o644) //nolint:errcheck
		}
	}
	return slices.Clone(out)
}

// publishedPorts: the host ports containers answer on right now
func publishedPorts(list []dockerPortsJSON) []int {
	out := []int{}
	for _, c := range list {
		for _, p := range c.Ports {
			if p.PublicPort > 0 && !strings.HasPrefix(p.IP, "127.") && p.IP != "::1" && !slices.Contains(out, p.PublicPort) {
				out = append(out, p.PublicPort)
			}
		}
	}
	slices.Sort(out)
	return out
}

// GET /api/goodiecat/removed-ports: host ports of removed containers, used
// by the page to hide links to them. Docker unreachable -> nothing hidden.
func (a *application) handleGoodiecatRemovedPorts(w http.ResponseWriter, r *http.Request) {
	if !a.goodiecatCanRead(w, r) {
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()
	client := a.goodiecatDocker()
	req, err := client.newRequest(ctx, "GET", "/containers/json?all=true")
	if err == nil {
		var resp *http.Response
		if resp, err = client.http.Do(req); err == nil {
			defer resp.Body.Close()
			var list []dockerPortsJSON
			if resp.StatusCode == http.StatusOK && json.NewDecoder(resp.Body).Decode(&list) == nil {
				writeGoodiecatJSON(w, http.StatusOK, map[string]any{"ok": true, "ports": a.goodiecatPorts().update(list), "own": publishedPorts(list)})
				return
			}
		}
	}
	writeGoodiecatJSON(w, http.StatusOK, map[string]any{"ok": false, "ports": []int{}})
}
