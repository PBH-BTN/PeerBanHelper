package pow

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
)

// Server mirrors Java's util/pow/PoWServer.java (SHA-256 leading-zero-bits Proof-of-Work captcha).
type Server struct {
	Challenge      []byte
	DifficultyBits int
	Algorithm      string
}

func NewServer(difficultyBits int) (*Server, error) {
	if difficultyBits < 0 || difficultyBits > 256 {
		return nil, errors.New("invalid difficulty bits")
	}
	ch := make([]byte, 32)
	if _, err := rand.Read(ch); err != nil {
		return nil, err
	}
	return &Server{
		Challenge:      ch,
		DifficultyBits: difficultyBits,
		Algorithm:      "SHA-256",
	}, nil
}

func (s *Server) ChallengeHex() string {
	return hex.EncodeToString(s.Challenge)
}

func (s *Server) Verify(nonce []byte) bool {
	h := sha256.New()
	h.Write(s.Challenge)
	h.Write(nonce)
	sum := h.Sum(nil)
	return hasLeadingZeroBits(sum, s.DifficultyBits)
}

// Solve mirrors Java's util/pow/PoWClient.java.
func Solve(challenge []byte, difficultyBits int) []byte {
	var nonce [8]byte
	for i := uint64(0); ; i++ {
		binary.BigEndian.PutUint64(nonce[:], i)
		h := sha256.New()
		h.Write(challenge)
		h.Write(nonce[:])
		if hasLeadingZeroBits(h.Sum(nil), difficultyBits) {
			out := make([]byte, 8)
			copy(out, nonce[:])
			return out
		}
	}
}

func hasLeadingZeroBits(hash []byte, bits int) bool {
	fullBytes := bits / 8
	remBits := bits % 8
	for i := 0; i < fullBytes; i++ {
		if hash[i] != 0 {
			return false
		}
	}
	if remBits > 0 {
		mask := byte(0xFF << (8 - remBits))
		return (hash[fullBytes] & mask) == 0
	}
	return true
}
