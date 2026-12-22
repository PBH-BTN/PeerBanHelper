package monitor

import (
	"context"
	"strings"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
	"github.com/PBH-BTN/peerbanhelper-go/internal/storage"
)

// Service mirrors Java's 4 monitor modules in module/impl/monitor:
// 1. ActiveMonitoringModule (traffic journal recording)
// 2. PeerRecordingServiceModule (peer_records upsert)
// 3. SessionAnalyseServiceModule (peer_connection_metrics flag aggregation)
// 4. SwarmTrackingModule (tracked_swarm upsert)
type Service struct {
	store *storage.Store
}

func NewService(store *storage.Store) *Service {
	return &Service{store: store}
}

// RecordTraffic mirrors ActiveMonitoringModule.
func (s *Service) RecordTraffic(ctx context.Context, downloaderID string, uploaded, downloaded int64) error {
	if s.store == nil {
		return nil
	}
	return s.store.RecordTrafficSample(ctx, downloaderID, time.Now(), uploaded, downloaded)
}

// OnPeersRetrieved runs PeerRecordingServiceModule, SessionAnalyseServiceModule, and SwarmTrackingModule
// over a batch of peers retrieved from a downloader for a torrent.
func (s *Service) OnPeersRetrieved(ctx context.Context, downloaderID string, torrent domain.Torrent, peers []domain.Peer) error {
	if s.store == nil || len(peers) == 0 {
		return nil
	}
	now := time.Now()
	bucket := now.Truncate(time.Hour).UnixMilli()
	metric := storage.PeerConnectionMetric{
		TimeframeAt: bucket,
		Downloader:  downloaderID,
	}
	torrentID, _ := s.store.UpsertTorrent(ctx, torrent)

	for _, p := range peers {
		if !p.Address.IsValid() {
			continue
		}
		ip := p.Address.Unmap().String()

		// 1. PeerRecordingServiceModule
		_ = s.store.UpsertPeerRecord(ctx, storage.PeerRecord{
			Address:       ip,
			Port:          p.Port,
			TorrentID:     torrentID,
			Downloader:    downloaderID,
			PeerID:        p.PeerID,
			ClientName:    p.ClientName,
			Uploaded:      p.Uploaded,
			UploadSpeed:   p.UploadSpeed,
			Downloaded:    p.Downloaded,
			DownloadSpeed: p.DownloadSpeed,
			LastFlags:     p.Flags,
			FirstTimeSeen: now.UnixMilli(),
			LastTimeSeen:  now.UnixMilli(),
		})

		// 2. SwarmTrackingModule
		_ = s.store.UpsertTrackedSwarm(ctx, storage.TrackedSwarmEntry{
			IP:                 ip,
			Port:               p.Port,
			InfoHash:           torrent.Hash,
			TorrentIsPrivate:   torrent.Private,
			TorrentSize:        torrent.Size,
			Downloader:         downloaderID,
			DownloaderProgress: torrent.Progress,
			PeerID:             p.PeerID,
			ClientName:         p.ClientName,
			PeerProgress:       p.Progress,
			Uploaded:           p.Uploaded,
			Downloaded:         p.Downloaded,
			LastFlags:          p.Flags,
			FirstTimeSeen:      now.UnixMilli(),
			LastTimeSeen:       now.UnixMilli(),
		})

		// 3. SessionAnalyseServiceModule (libtorrent standard peer flags)
		metric.TotalConnections++
		flags := p.Flags
		if strings.Contains(flags, "I") {
			metric.IncomingConnections++
		}
		if strings.Contains(flags, "D") {
			metric.RemoteRefuseTransferToClient++
		}
		if strings.Contains(flags, "d") {
			metric.RemoteAcceptTransferToClient++
		}
		if strings.Contains(flags, "U") {
			metric.LocalRefuseTransferToPeer++
		}
		if strings.Contains(flags, "u") {
			metric.LocalAcceptTransferToPeer++
		}
		if strings.Contains(flags, "O") {
			metric.OptimisticUnchoke++
		}
		if strings.Contains(flags, "H") {
			metric.FromDHT++
		} else if strings.Contains(flags, "X") {
			metric.FromPEX++
		} else if strings.Contains(flags, "L") {
			metric.FromLSD++
		} else {
			metric.FromTrackerOrOther++
		}
		if strings.Contains(flags, "E") {
			metric.RC4Encrypted++
		} else if strings.Contains(flags, "e") {
			metric.PlainTextEncrypted++
		}
		if strings.Contains(flags, "P") {
			metric.UTPSocket++
		} else {
			metric.TCPSocket++
		}
	}

	return s.store.UpsertPeerConnectionMetric(ctx, metric)
}
