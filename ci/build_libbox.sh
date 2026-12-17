#!/bin/bash
# Builds sing-box libbox.aar for Android. Run from the sing-box checkout.
set -euxo pipefail
python3 - <<'PY'
p = 'cmd/internal/build_libbox/main.go'
s = open(p).read()
# only the main (API 23+) variant
i = s.index('// Build legacy variant')
j = s.index('}, bindTarget)', i) + len('}, bindTarget)')
s = s[:i] + s[j:]
s = s.replace('legacyTags := ', '_ = ')
# naive outbound needs cronet, which does not link with the runner NDK; not used by Fortochka
s = s.replace('"with_naive_outbound", ', '')
# tailscale is not used either
s = s.replace('sharedTags = append(sharedTags, "with_tailscale"', 'sharedTags = append(sharedTags[:0:0], sharedTags...); _ = append(sharedTags, "with_tailscale"')
open(p, 'w').write(s)
PY
grep -n "sharedTags" cmd/internal/build_libbox/main.go | head
make lib_install
export PATH=$PATH:$(go env GOPATH)/bin
go run ./cmd/internal/build_libbox -target android
mkdir -p ../app/libs
cp libbox.aar ../app/libs/libbox.aar
ls -la ../app/libs
