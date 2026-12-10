# bifromq-k8s as a files-only image: one shaded pf4j jar at
# /bifromq-k8s.jar and nothing else. Mount it (a Kubernetes image volume, or
# `docker run --mount type=image`) as the broker's plugins folder, so the official apache/bifromq
# image runs unmodified.
#
# The Java toolchain stays in the build stage; `mvn verify` there runs every test, so a red test
# fails the image build. `-C` fails the build on a downloaded artifact whose checksum does not
# match (Maven only warns by default). The build stage runs on the build host's own platform: the
# jar is the same for every platform the image is published for.
#
#   docker buildx build --build-arg VERSION=1.2.3 -t bifromq-k8s .
#   docker buildx build --build-arg VERSION=1.2.3 --target jar --output dist .   # the jar alone
#   docker buildx build --build-context jar=dist -t bifromq-k8s .   # an image of a jar built before
#
# The base is pinned by tag and digest. To refresh the digest (the multi-arch index digest):
#   docker buildx imagetools inspect maven:3.9-eclipse-temurin-17 --format '{{json .Manifest.Digest}}'
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-17@sha256:1a352420f7aba21f5ad08df31bab55f74c013fb491f1ae8ab1dd7ff9ed698584 AS build

ARG VERSION=0.0.0-SNAPSHOT
WORKDIR /src
COPY pom.xml ./
COPY deploy ./deploy
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -C -Drevision="$VERSION" verify \
 && cp target/bifromq-k8s.jar "/bifromq-k8s-$VERSION.jar"

# The jar alone under its versioned name, for `--target jar --output <dir>` (release assets).
FROM scratch AS jar
COPY --from=build /bifromq-k8s-*.jar /

# The image: the jar alone, at a fixed path, taken from the `jar` stage. A release's image passes
# the release's own assets as that stage (`--build-context jar=dist`), so the image holds the very
# jar SHA256SUMS lists instead of a second build of it.
FROM scratch
COPY --from=jar /bifromq-k8s-*.jar /bifromq-k8s.jar
