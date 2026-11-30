package releasemanifest

import (
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"os"
	"strings"

	"synesis/bootstrap/internal/payload"
)

// PlaceholderTrustRootHex is the development public key a source build carries
// until the owner pins the real release key in bootstrap/main.go. No private key
// exists for it, so no signed manifest verifies against it.
const PlaceholderTrustRootHex = "d75a9801d7b3e3c7e8c8f6f5e4d6f6e4e4b8a7a7c8d9e0f1a2b3c4d5e6f70809"

// AcceptancePublicKeyEnv names the variable that carries the explicit local
// acceptance trust root. It never weakens the release trust root.
const AcceptancePublicKeyEnv = "SYNESIS_ACCEPTANCE_MANIFEST_PUBLIC_KEY_B64"

// errInvalidManifest is the one answer for every rejected signature, so a
// rejection tells a forger nothing about which check failed.
var errInvalidManifest = errors.New("manifest signature or contents invalid")

// Verify enforces the project's trust policy for a downloaded manifest: it
// must carry a valid Ed25519 signature from trustRoot, unless it has no
// signature at all and is explicitly self-declared developmentOnly. A nil
// signature can only reach this function via the one bypass path in
// FetchManifest (local file:// URL with a missing or empty .sig), so this is
// the single place that decides whether that bypass is actually honored.
//
// With acceptance set, the manifest must instead be a signed development
// bundle whose key is the one named by AcceptancePublicKeyEnv.
func Verify(trustRoot ed25519.PublicKey, m Manifest, data, signature []byte, acceptance bool) error {
	unsigned := len(signature) == 0
	if acceptance {
		return verifyAcceptance(m, data, signature, unsigned)
	}
	if unsigned && !m.DevelopmentOnly {
		return errInvalidManifest
	}
	if !unsigned && !ed25519.Verify(trustRoot, data, signature) {
		return errInvalidManifest
	}
	return nil
}

// AcceptanceKeyID is the identifier a development manifest carries as
// signingKeyId: the hex SHA-256 of the acceptance public key.
func AcceptanceKeyID(public ed25519.PublicKey) string {
	return payload.Digest(public)
}

// EncodeSignature is the detached-signature file format: the base64 of the
// raw signature followed by a newline. FetchManifest reads it back.
func EncodeSignature(signature []byte) string {
	return base64.StdEncoding.EncodeToString(signature) + "\n"
}

// verifyAcceptance accepts only a signed development manifest whose key ID and
// signature match the acceptance public key.
func verifyAcceptance(m Manifest, data, signature []byte, unsigned bool) error {
	if !m.DevelopmentOnly || unsigned {
		return errors.New("acceptance manifest must be signed development bundle")
	}
	public, err := acceptancePublicKey()
	if err != nil || m.SigningKeyID != AcceptanceKeyID(public) || !ed25519.Verify(public, data, signature) {
		return errInvalidManifest
	}
	return nil
}

// acceptancePublicKey decodes the Ed25519 key named by AcceptancePublicKeyEnv.
func acceptancePublicKey() (ed25519.PublicKey, error) {
	data, err := base64.StdEncoding.DecodeString(strings.TrimSpace(os.Getenv(AcceptancePublicKeyEnv)))
	if err != nil || len(data) != ed25519.PublicKeySize {
		return nil, errors.New("acceptance public key is not a valid Ed25519 key")
	}
	return ed25519.PublicKey(data), nil
}
