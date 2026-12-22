package bitcomet

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"encoding/base64"
	"fmt"
)

// EncryptCredential matches Java BCAESTool.credential(json, cid) byte-for-byte:
// [0x03, 0x01, salt1(8), salt2(8), iv(16), aes256cbc_pkcs7(json), hmac_sha256(header+ciphertext)].
func EncryptCredential(plaintextJSON, clientID string) (string, error) {
	t := make([]byte, 8)
	r := make([]byte, 8)
	iv := make([]byte, aes.BlockSize)
	if _, err := rand.Read(t); err != nil {
		return "", err
	}
	if _, err := rand.Read(r); err != nil {
		return "", err
	}
	if _, err := rand.Read(iv); err != nil {
		return "", err
	}

	encKey, err := pbkdf2.Key(sha1.New, clientID, t, 10000, 32)
	if err != nil {
		return "", fmt.Errorf("pbkdf2 enc key: %w", err)
	}
	macKey, err := pbkdf2.Key(sha1.New, clientID, r, 10000, 32)
	if err != nil {
		return "", fmt.Errorf("pbkdf2 mac key: %w", err)
	}

	block, err := aes.NewCipher(encKey)
	if err != nil {
		return "", err
	}
	padded := pkcs7Pad([]byte(plaintextJSON), aes.BlockSize)
	ciphertext := make([]byte, len(padded))
	cipher.NewCBCEncrypter(block, iv).CryptBlocks(ciphertext, padded)

	var msg bytes.Buffer
	msg.WriteByte(3)
	msg.WriteByte(1)
	msg.Write(t)
	msg.Write(r)
	msg.Write(iv)
	msg.Write(ciphertext)

	mac := hmac.New(sha256.New, macKey)
	mac.Write(msg.Bytes())
	msg.Write(mac.Sum(nil))

	return base64.StdEncoding.EncodeToString(msg.Bytes()), nil
}

func pkcs7Pad(data []byte, blockSize int) []byte {
	pad := blockSize - (len(data) % blockSize)
	return append(data, bytes.Repeat([]byte{byte(pad)}, pad)...)
}
