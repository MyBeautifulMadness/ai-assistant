FROM mcr.microsoft.com/dotnet/sdk:10.0.405@sha256:20ea3ff66cb468380b277c332b64cf816a385e44179a11f43fbd9385de4b0f60
ENV DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1
WORKDIR /opt/checks
COPY dependencies.csproj .
RUN dotnet restore dependencies.csproj --packages /tmp/seed && mkdir /opt/feed && \
    find /tmp/seed -name '*.nupkg' -exec cp '{}' /opt/feed/ \; && rm -rf /tmp/seed obj
RUN apt-get update && apt-get install -y --no-install-recommends unzip libfontconfig1 libx11-6 libgl1 && \
    rm -rf /var/lib/apt/lists/* && \
    curl -fsSL --retry 3 https://github.com/godotengine/godot/releases/download/4.8-stable/Godot_v4.8-stable_mono_linux_x86_64.zip -o engine.zip && \
    echo '1f1c74707951bb597000bdeaabf5b2ce3df30db558abb5c6a8acd626893bd2cce17b53bca544e1f5ef7431e24670195220e77c236cf4c6eb84e07b0dd337ca6c  engine.zip' | sha512sum -c - && \
    unzip -q engine.zip && rm engine.zip && \
    ln -s /opt/checks/Godot_v4.8-stable_mono_linux_x86_64/Godot_v4.8-stable_mono_linux.x86_64 /usr/local/bin/godot && \
    godot --headless --version
RUN apt-get update && apt-get install -y --no-install-recommends python3-minimal python3-yaml && \
    rm -rf /var/lib/apt/lists/* && pwsh -NoLogo -NoProfile -Command '$PSVersionTable.PSVersion'
ENV POWERSHELL_TELEMETRY_OPTOUT=1
RUN curl -fsSL --retry 3 https://api.nuget.org/v3-flatcontainer/coverlet.console/6.0.4/coverlet.console.6.0.4.nupkg -o /opt/feed/coverlet.console.6.0.4.nupkg && \
    echo 'bdff04b28d6322049d109d1825d731f14e0f81965271d541a6a01e8f04f464489cf9a627cd7a50de3b8fce19a7d2dbd35e694d2e71a9b3109f9d4c916c926b71  /opt/feed/coverlet.console.6.0.4.nupkg' | sha512sum -c -
COPY verify.sh verify-input.ps1 verify-python.py verify-workflows.py verify-coverage.py /opt/checks/
RUN sed -i 's/\r$//' /opt/checks/verify.sh
LABEL assistant_checks="4"
USER 10001:10001
ENTRYPOINT ["/bin/sh", "/opt/checks/verify.sh"]
