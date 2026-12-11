# Akatsuki Reader Server image (built by .github/workflows/akatsuki-sync.yml from the release jar).
FROM eclipse-temurin:21-jre-noble

RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      xvfb libnss3 libatk1.0-0t64 libatk-bridge2.0-0t64 libcups2t64 libdrm2 libxkbcommon0 libxcomposite1 \
      libxdamage1 libxfixes3 libxrandr2 libgbm1 libpango-1.0-0 libcairo2 libasound2t64 libxshmfence1 tini \
 && rm -rf /var/lib/apt/lists/* \
 # The Ubuntu base image already has an "ubuntu" user with UID 1000; free the UID for akatsuki.
 && (userdel --remove ubuntu 2>/dev/null || true) \
 && useradd --create-home --uid 1000 akatsuki \
 # Create the data volume owned by akatsuki; otherwise Docker creates it owned by root and the server cannot write.
 && install -d -o akatsuki -g akatsuki /home/akatsuki/data

COPY akatsuki-server.jar /opt/akatsuki-server/akatsuki-server.jar

USER akatsuki
ENV DATA_DIR=/home/akatsuki/data \
    JAVA_OPTS="-Xmx1g"
VOLUME /home/akatsuki/data
EXPOSE 4567

# Settings can be passed as -Dsuwayomi.tachidesk.config.server.<setting>=<value> in AKATSUKI_OPTS.
ENTRYPOINT ["tini", "--", "sh", "-c", "exec xvfb-run -a -s '-screen 0 1280x1024x24' java $JAVA_OPTS -Djava.awt.headless=false -Dsuwayomi.tachidesk.config.server.rootDir=$DATA_DIR -Dsuwayomi.tachidesk.config.server.ip=0.0.0.0 -Dsuwayomi.tachidesk.config.server.systemTrayEnabled=false -Dsuwayomi.tachidesk.config.server.initialOpenInBrowserEnabled=false $AKATSUKI_OPTS -jar /opt/akatsuki-server/akatsuki-server.jar"]
