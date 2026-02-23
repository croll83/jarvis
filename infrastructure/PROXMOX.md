# Proxmox Host — Setup Manuale

Operazioni manuali sull'host Proxmox che non possono essere automatizzate.
I container LXC e le VM sono creati da **Terraform** (`infrastructure/terraform/`),
il software e' configurato da **Ansible** (`infrastructure/ansible/`).
Questa guida copre solo i passaggi che devono essere eseguiti direttamente sull'host.

---

## Prerequisiti

| Requisito | Minimo | Consigliato |
|-----------|--------|-------------|
| Proxmox VE | 7.4+ | 8.x |
| CPU host | 8 core | 32 vCPU (Intel Core i9) |
| RAM host | 32 GB | 64 GB |
| Disco | 500 GB SSD | 2 TB NVMe |
| GPU | NVIDIA con 8 GB VRAM | RTX 5070 Laptop 8 GB |

---

## 1. Installare il driver NVIDIA sull'host Proxmox

> **IMPORTANTE**: Il driver NVIDIA va installato sull'**HOST** Proxmox, NON nei container LXC.
> L'LXC condivide il kernel dell'host, quindi ha accesso diretto ai device GPU
> tramite device binding (`/dev/nvidia*` + cgroup2). Nessun PCIe passthrough necessario.

```bash
# SSH nell'host Proxmox
ssh root@<proxmox-ip>

# Disabilita i repo enterprise (aggiungi Enabled: no)
echo -e "\nEnabled: no" >> /etc/apt/sources.list.d/pve-enterprise.sources
echo -e "\nEnabled: no" >> /etc/apt/sources.list.d/ceph.sources

# Crea il repo pve no-subscription
cat > /etc/apt/sources.list.d/pve-no-subscription.sources <<EOF
Types: deb
URIs: http://download.proxmox.com/debian/pve
Suites: trixie
Components: pve-no-subscription
Signed-By: /usr/share/keyrings/proxmox-archive-keyring.gpg
EOF

# Crea il repo ceph no-subscription
cat > /etc/apt/sources.list.d/ceph-no-subscription.sources <<EOF
Types: deb
URIs: http://download.proxmox.com/debian/ceph-squid
Suites: trixie
Components: no-subscription
Signed-By: /usr/share/keyrings/proxmox-archive-keyring.gpg
EOF

# Trova e patcha il file JS della web UI
sed -Ezi.bak "s/(Ext\.Msg\.show\(\{\s+title: gettext\('No valid sub)/void\(\{ \/\/\1/g" /usr/share/javascript/proxmox-widget-toolkit/proxmoxlib.js

# Riavvia il servizio web
systemctl restart pveproxy.service

# Aggiorna il sistema
apt update && apt upgrade -y

# Installa i kernel headers (necessari per il driver)
apt install -y pve-headers-$(uname -r)

# Aggiungi il repository contrib e non-free
# (Proxmox 8.x / Debian Bookworm)
sed -i 's/main/main contrib non-free non-free-firmware/g' /etc/apt/sources.list
apt update

# Installa il driver NVIDIA
apt install -y pve-headers build-essential pkg-config libglvnd-dev

# Scarica il driver 580 (ultimo disponibile)
cd /tmp
wget https://download.nvidia.com/XFree86/Linux-x86_64/580.126.09/NVIDIA-Linux-x86_64-580.126.09.run

# Rendi eseguibile e installa
chmod +x NVIDIA-Linux-x86_64-580.126.09.run
./NVIDIA-Linux-x86_64-580.126.09.run --no-questions --ui=none --disable-nouveau

# Se ti chiede di fare blacklist di nouveau, accetta.

# Dopo l'installazione: Verifica
nvidia-smi

# Riavvia l'host
reboot
```

Dopo il reboot, verifica il driver:

```bash
nvidia-smi
```

Deve mostrare la GPU con nome, temperatura, VRAM e driver version.

```bash
# Abilita persistence mode
nvidia-smi -pm 1

# Crea un servizio per i device nodes (mancano /dev/nvidia*)
cat > /etc/systemd/system/nvidia-dev.service <<EOF
[Unit]
Description=Create NVIDIA device nodes
After=nvidia-persistenced.service

[Service]
Type=oneshot
ExecStart=/usr/bin/nvidia-smi -L
RemainAfterExit=yes

[Install]
WantedBy=multi-user.target
EOF

systemctl enable nvidia-dev.service

cat > /etc/systemd/system/nvidia-persistenced.service <<EOF
[Unit]
Description=NVIDIA Persistence Daemon
Wants=syslog.target

[Service]
Type=forking
ExecStart=/usr/bin/nvidia-persistenced --user root
ExecStopPost=/bin/rm -rf /var/run/nvidia-persistenced

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable --now nvidia-persistenced
systemctl status nvidia-persistenced
```

---

## 2. Identificare i device NVIDIA

Dopo il reboot, identifica i device e i major number. Servono per compilare
`terraform.tfvars` (`gpu_devices` e `gpu_cgroup_device_majors`).

```bash
# Elenca tutti i device NVIDIA
ls -la /dev/nvidia*
```

Output tipico:

```
crw-rw-rw- 1 root root 195,   0 ... /dev/nvidia0
crw-rw-rw- 1 root root 195, 255 ... /dev/nvidiactl
crw-rw-rw- 1 root root 195, 254 ... /dev/nvidia-modeset
crw-rw-rw- 1 root root 507,   0 ... /dev/nvidia-uvm
crw-rw-rw- 1 root root 507,   1 ... /dev/nvidia-uvm-tools
cr--------  1 root root 510,   1 ... nvidia-cap1
cr--r--r--  1 root root 510,   2 ... nvidia-cap2
```

Prendi nota dei **major number** (195, 507, 510 nel tuo caso): servono per `gpu_cgroup_device_majors` in `terraform.tfvars`.

---

## 3. Crea API token per Terraform

Terraform si connette alle API Proxmox dal tuo Mac. Serve un token dedicato:

```bash
pveum user add terraform@pve
pveum role add TerraformRole -privs "Datastore.AllocateSpace Datastore.Audit \
  Pool.Allocate Sys.Audit Sys.Console Sys.Modify SDN.Use VM.Allocate VM.Audit \
  VM.Clone VM.Config.CDROM VM.Config.Cloudinit VM.Config.CPU VM.Config.Disk \
  VM.Config.HWType VM.Config.Memory VM.Config.Network VM.Config.Options \
  VM.Migrate VM.PowerMgmt"
pveum aclmod / -user terraform@pve -role TerraformRole
pveum user token add terraform@pve provider --privsep=0
```

L'ultimo comando restituisce il token — copialo nel `terraform.tfvars` sul Mac come `proxmox_api_token`.

---

## 4. Configurazione cgroup GPU (Riferimento)

> **Nota:** Terraform genera automaticamente lo script `configure-gpu.sh` che esegue
> questa configurazione. Dopo `terraform apply`, copialo ed eseguilo sull'host:
> ```bash
> scp infrastructure/terraform/configure-gpu.sh root@<proxmox-ip>:~/
> ssh root@<proxmox-ip> "bash ~/configure-gpu.sh"
> ```
> La sezione seguente documenta cosa fa lo script, per riferimento.

Lo script modifica `/etc/pve/lxc/<CT_ID>.conf` aggiungendo:

```
# Device NVIDIA - mount
lxc.mount.entry: /dev/nvidia0 dev/nvidia0 none bind,optional,create=file 0 0
lxc.mount.entry: /dev/nvidiactl dev/nvidiactl none bind,optional,create=file 0 0
lxc.mount.entry: /dev/nvidia-uvm dev/nvidia-uvm none bind,optional,create=file 0 0
lxc.mount.entry: /dev/nvidia-uvm-tools dev/nvidia-uvm-tools none bind,optional,create=file 0 0

# cgroup2 - permetti accesso ai device NVIDIA
lxc.cgroup2.devices.allow: c 195:* rwm
lxc.cgroup2.devices.allow: c 507:* rwm
lxc.cgroup2.devices.allow: c 510:* rwm
```

> **NOTA**: I major number possono variare tra sistemi. Verifica sempre con
> `ls -la /dev/nvidia*` sull'host (vedi sezione 2).

### Verifica GPU nel container

Dopo aver eseguito `configure-gpu.sh`:

```bash
# Riavvia il container (lo script lo fa automaticamente)
pct stop <CT_ID> && pct start <CT_ID>

# Entra nel container
pct enter <CT_ID>

# Verifica che i device NVIDIA siano visibili
ls -la /dev/nvidia*
```

I device devono essere presenti dentro il container.

---

## 5. Configurazione Rete (riferimento)

### IP Statico (consigliato per server)

Configurabile dalla Web UI di Proxmox: Container > Network > Edit.

Oppure da CLI sull'host Proxmox:

```bash
# Imposta IP statico per il container 100
pct set 100 -net0 name=eth0,bridge=vmbr0,ip=192.168.1.50/24,gw=192.168.1.1
```

In alternativa, dentro il container (Ubuntu con Netplan):

```bash
sudo nano /etc/netplan/10-lxc.yaml
```

```yaml
network:
  version: 2
  ethernets:
    eth0:
      dhcp4: false
      addresses:
        - 192.168.1.50/24
      routes:
        - to: default
          via: 192.168.1.1
      nameservers:
        addresses:
          - 8.8.8.8
          - 1.1.1.1
```

```bash
sudo netplan apply
```

### Port Forwarding (se necessario)

Se JARVIS deve essere raggiungibile dall'esterno (es. webhook Telegram), configura il port forwarding sul tuo router:

| Porta esterna | Porta interna | Servizio |
|--------------|--------------|----------|
| 443 | 5000 | Orchestrator (via reverse proxy) |

In alternativa, usa **Tailscale** per accesso sicuro senza port forwarding.

---

## 6. Risorse Consigliate (LXC-JARVIS)

| Risorsa | Minimo | Consigliato |
|---------|--------|-------------|
| vCPU | 4 | 6-8 |
| RAM | 16 GB | 24-32 GB |
| Disco | 100 GB SSD | 200 GB NVMe |
| GPU VRAM (host) | 8 GB | 12-16 GB |

---

## 7. Setup SSH (riferimento)

### Dal container LXC

```bash
# Verifica che SSH sia attivo
sudo systemctl status sshd

# Se non installato
sudo apt install -y openssh-server
sudo systemctl enable --now sshd
```

### Dal tuo Mac (accesso senza password)

```bash
# Genera chiave SSH (se non ne hai una)
ssh-keygen -t ed25519 -C "jarvis-admin"

# Copia la chiave sul container
ssh-copy-id jarvis@192.168.1.50

# Testa l'accesso
ssh jarvis@192.168.1.50
```

### Hardening SSH (opzionale ma consigliato)

```bash
sudo nano /etc/ssh/sshd_config
```

Modifica:

```
PermitRootLogin no
PasswordAuthentication no
PubkeyAuthentication yes
```

```bash
sudo systemctl restart sshd
```

---

## 8. Verifica Installazione

```bash
# Dal container LXC, verifica il sistema
uname -a              # Kernel Linux
free -h               # RAM disponibile
df -h                 # Spazio disco
ip a                  # IP assegnato
ls -la /dev/nvidia*   # Device GPU visibili nel container
```

---

## 9. Desktop locale sull'host Proxmox (KVM switch virtuale)

Per usare lo schermo, tastiera e mouse fisici collegati all'AtomMan per controllare
le VM (Workstation, HAOS, ecc.), installa un desktop leggero **direttamente sull'host Proxmox**.
Questo ti permette di switchare tra VM come un KVM switch virtuale, senza un PC esterno.

```bash
# Dalla console locale dell'host Proxmox (o via SSH)

# Installa XFCE leggero + Remmina (client RDP multi-tab)
apt update
apt install -y xfce4 xfce4-terminal lightdm remmina remmina-plugin-rdp

# LightDM si avvia automaticamente — lo schermo locale mostra il login
# Username: root (o l'utente Proxmox)
```

### Dopo il login XFCE sull'host

1. Apri **Remmina**
2. Crea una nuova connessione RDP:
   - Protocollo: RDP
   - Server: `192.168.1.60` (IP della VM Workstation)
   - Username/password: quelli della VM
3. Salva e connetti — **F11** per full screen
4. Per aggiungere altre VM in futuro: nuova connessione Remmina → IP della VM
5. Switcha tra VM con le **tab di Remmina** o Alt+Tab
6. Apri il browser e vai a `https://localhost:8006` per la **Proxmox Web UI** sullo schermo locale

### Accesso rapido alla console Proxmox

Dallo stesso desktop XFCE sull'host, puoi gestire tutto:
- **Remmina**: RDP verso VM Workstation, HAOS, altre VM
- **Browser**: Proxmox Web UI (`https://localhost:8006`) per gestire VM, backup, storage, rete
- **Terminale**: accesso diretto all'host per comandi `pct`, `qm`, `nvidia-smi`, ecc.

> **Note:**
> - Va fatto una sola volta — il desktop persiste tra i reboot.
> - XFCE sull'host consuma ~200-300 MB RAM — trascurabile su 64 GB.
> - Le VM devono avere **xrdp** installato per essere raggiungibili via RDP.
>   Per la VM Workstation, Ansible `workstation.yml` lo installa automaticamente.
> - Se non ti serve il desktop locale (es. gestisci tutto via SSH/Web UI da un altro PC),
>   puoi saltare questo step.
