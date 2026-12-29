# Storage Manager (file gateway and S3 proxy)

In the admin UI: **Platform → Storage Manager**.

The page has four tabs:

- **Storage systems**: a table of every storage system (name, kind, where the files are, address, who has access).
  **Add storage system** is a three-step guide: where the files are → the address → who gets in. Each step is saved when
  you continue, and the last screen shows the credentials once, with commands ready to copy. Click a row to manage one
  storage system: test it, add or change its address, give or take away access, and see how to connect.
- **Access keys**: every key, the storage systems it reaches, and its sign-in options (SFTP, SSH keys, OAuth).
- **Settings**: one address for all storage systems (needed by S3 tools), and the SFTP and SCP listener.
- **Activity**: the latest requests, per key.

Nothing has to be made in a fixed order. An access key can be created before any storage system exists and associated
later, and a storage system can be saved without a route or a key. Each storage system's page has two "associate"
sections: **Associate a route** (an existing route, or a new address) and **Associate an access key** (an existing key,
or a new one). From a key, **Edit access** associates it with storage systems.

Related things are one click apart: a storage system links to its routes, its keys and its activity; a key links to the
storage systems it reaches and to its OAuth client.

Give a partner S3 access to one folder of your bucket without giving them AWS credentials, a role in your account or even
the bucket's name. The partner gets an endpoint, a bucket name, an access key and a secret, all issued by ScaleGuard, and
uses them with any S3 tool:

```
aws s3 ls s3://acme-inbox/ --endpoint-url https://files.yourcompany.com
aws s3 cp report.csv s3://acme-inbox/2026/ --endpoint-url https://files.yourcompany.com
```

ScaleGuard checks the partner's signature, maps the request to the real bucket and folder, signs it again with the real
credentials and streams the answer back. Nothing happens until you add a route on the **Storage Manager** page.

## Routes and storages

The storage is a route **target**, like a host group, a site or a cloud function. So everything a route offers applies to
it without anything extra: certificate, rate limit, firewall, IP allow and deny lists, sign-in, analytics, alerts.

- **Create a route** from the Storage Manager page (enter the host name), or **use an existing route**: choose it under
  "or an existing route" and the storage becomes its target, with the route's other settings untouched.
- A route **serves all shares** (`https://host/{share}/…`; this is the form S3 tools need) or **one share** at its root
  (`https://files.partner-a.com/2026/report.csv`), for the REST calls.
- **Disassociate** (on a route's row) makes the route stop serving the storage. A route that pointed somewhere else
  before goes back to that target, and an OAuth requirement the storage put on it is taken off again, so it is as it
  was. A route that was created for the storage stays without a target (requests get the server's default answer) until
  you associate it again, give it another target or delete it under Routes.
- **Disassociate** on an access key's row (under "Who has access") takes that storage system away from the key. The key
  stays, with its other storage systems.
- **Certificate:** an `https://` route asks for its certificate as soon as it is created, like any route. That needs the
  host name's DNS to point at this server and takes up to a minute. The storage system's page shows where it stands
  ("Requesting certificate", "Certificate active", or "No certificate" with the reason, such as a missing DNS record) and
  has **Request certificate** to try again once the reason is fixed.
- Give routes their own host names. Two routes on one host are matched in the order they were created, not by the longer
  path.

## Signing in, the convenient way

Each partner entry has its access key and secret from the start (S3 tools, `curl -u key:secret`, SFTP). For OAuth, open
the partner's **Edit access** and press **Create OAuth credentials**: that one step makes an OAuth client for the
partner, links it, and sets the storage routes to accept its tokens (a route that already asks for another app's tokens
is left alone and named). The client id and secret are shown once, with the two `curl` lines to get a token and use it.
Pressing it again gives a new secret; the old secret and the tokens issued with it stop working at once.

## Set up

1. **Address**: the host name partners use, for example `files.yourcompany.com`. It becomes a normal route (target scheme
   `s3`), so its certificate, rate limit and IP allow list are set on the route like for any other.
2. **Storage**: for an S3 bucket its name, region, access key and secret (and an endpoint for R2, MinIO, Backblaze and other
   S3-compatible stores); or an SFTP or FTP server (see below). Give this login only the rights partners should ever have.
3. **Share**: the bucket name partners see, and the folder of the real bucket behind it. **Test** lists one name with the
   saved credentials.
4. **Access key**: with the storage systems it may use and what it may do in each (read, write, list, delete),
   optionally with an end date. The secret is shown once. Keys can be shared: one key can reach several storage systems
   (add them under the key's **Edit access**, or under "Who has access" on a storage system), and a storage system can
   have several keys. Give separate keys where you want to be able to end one party's access without affecting another.

To end a partner's access, switch the key off or delete it; it takes effect on the next request.

## What partners can do

| Works | Not yet (answered with `NotImplemented`) |
|---|---|
| Download, also parts of a file (ranges) and conditional requests | Uploads above the request size limit (multipart uploads) |
| Upload up to `scaleguard.maxBodyBytes` (10 MB unless changed) | Deleting many objects in one call (`aws s3 rm --recursive`, `sync --delete`) |
| Delete one object | Copying inside the bucket |
| List, with folders (`delimiter`) and paging | Presigned links |
| Metadata (`x-amz-meta-*`) and checksums | Versions, tags, ACLs, creating or deleting buckets |

Addresses are path-style (`https://host/share/object`), which the AWS CLI, boto3 and the other SDKs use on their own for a
custom endpoint. The region a partner configures does not matter.

A partner sees only names inside the share's folder: the folder is added to every request and taken off every name in a
list. Object names with `.` or `..` as a folder are refused. Errors of the real bucket reach the partner as an error code
only, never with its names.

## One way to manage files, whatever holds them

A storage can be an **S3 bucket**, an existing **SFTP server** (also the way to reach a server people use with `scp`: it is
the same SSH login), an existing **FTP server**, or a **folder on this server** (a local disk or anything mounted into
it: NFS, SMB, an attached volume). A share is a folder on any of them, and the same five calls work on
all, so nobody downstream needs an SFTP or FTP program, or the server's login:

| Call | Does |
|---|---|
| `GET /{share}/{folder}/` | Lists the folder: `{"path", "items": [{"name", "type": "file"\|"folder", "size", "modified"}]}`. `GET /` lists the shares |
| `GET /{share}/{file}` | Downloads it (also `Range: bytes=…` and `HEAD`) |
| `PUT /{share}/{file}` | Uploads it. A name ending in `/` makes a folder |
| `POST /{share}/{folder}/` | Saves what is posted as a new file with a generated name (`20261229-152805-066-a7296370.json`; the ending follows the content type) and answers with its path. JSON is checked to be valid. `POST` to a file name saves under that name |
| `DELETE /{share}/{name}` | Deletes a file or an empty folder. `?recursive=true` deletes a folder with everything in it |

```
curl -u ACCESS_KEY:SECRET https://files.yourcompany.com/acme-inbox/2026/
curl -u ACCESS_KEY:SECRET -T report.csv https://files.yourcompany.com/acme-inbox/2026/report.csv
curl -u ACCESS_KEY:SECRET -H 'Content-Type: application/json' -d '{"order":42}' https://files.yourcompany.com/acme-inbox/events/
curl -u ACCESS_KEY:SECRET -X DELETE "https://files.yourcompany.com/acme-inbox/2026/?recursive=true"
```

Sign in with the partner's access key and secret (as above) or with a ScaleGuard OAuth token (next section); both only
over HTTPS, and five wrong secrets lock an address out for 15 minutes. Answers and errors are JSON
(`{"error", "message"}`): 404 nothing by that name, 403 not allowed, 409 folder not empty, 400 a name that is not allowed.
Downloads are passed on as they arrive, so a large file never sits in the server's memory; uploads are limited by
`scaleguard.maxBodyBytes` (10 MB unless changed).

Adding a storage:

- **SFTP server:** host, port, login name, and a password or a private key (ECDSA or RSA, unencrypted). The server's
  **host key** is read on the first save and shown; compare it with the server's own. From then on a different key is
  refused, so nothing is ever sent to an impostor.
- **FTP server:** FTPS (explicit TLS) unless you choose otherwise, with the certificate checked against the host name.
  Plain FTP has to be confirmed, because its password and files travel readable between ScaleGuard and that server.
- **Folder on this server:** its full path, for example `/mnt/shared`. There is no login: ScaleGuard reads and writes it as
  the user it runs as, so that user's file permissions are the outer limit. Nothing outside the folder can be reached,
  neither by a name with `..` nor through a link inside the folder that points out of it (such links are not even
  listed). System folders, the whole disk and ScaleGuard's own data folder are refused as storage. Uploads are written
  beside their final name and moved into place, so nobody reads half a file. In a cluster every node needs the same
  folder at the same path (a shared mount), or each node serves its own copy.
- **Folder on the server:** shares live inside it. Names with `..`, a backslash or control characters never reach the
  server. If the login can follow links that lead out of that folder, so can a partner: limit the login on the server
  itself (a chroot) where that matters.

The S3 API (AWS CLI, SDKs) works on shares in S3 buckets only; SFTP and SCP towards partners (below) work on every kind.

## Other ways to sign in

The S3 key is one way in. A partner entry can have two more, both off until you switch them on under **Edit access**.
The shares and rights are the same whichever way the partner comes in.

### ScaleGuard OAuth tokens (for scripts and apps that speak plain HTTPS)

Press **Create OAuth credentials** in the partner's Edit access panel (above), or do it by hand: create an app and a client
under **App Security**, choose the client in the key's Edit access panel, and require that app's tokens under Sign-in on
the route. The partner then gets a token and uses it:

```
curl -u CLIENT_ID:CLIENT_SECRET -d grant_type=client_credentials https://files.yourcompany.com/oauth2/token
curl -H "Authorization: Bearer TOKEN" https://files.yourcompany.com/acme-inbox/2026/report.csv -o report.csv
curl -H "Authorization: Bearer TOKEN" -T report.csv https://files.yourcompany.com/acme-inbox/2026/report.csv
curl -H "Authorization: Bearer TOKEN" "https://files.yourcompany.com/acme-inbox?list-type=2&prefix=2026/"
```

The token is checked by the gateway itself (signature, expiry, the app it was issued for, revocation) before the request
reaches the share. Tokens are refused over plain HTTP. S3-signed requests keep working on the same address. S3 tools
themselves can't send tokens; they keep using the S3 key.

### SFTP and SCP

Set a port in the **SFTP and SCP** card (for example 2022; 2222 is ScaleGuard's tunnel port), and switch **May use SFTP and
SCP** on for each partner who should have it. Each share is a folder:

```
sftp -P 2022 SGXXXXXXXXXXXXXXXXXX@files.yourcompany.com
scp  -P 2022 report.csv SGXXXXXXXXXXXXXXXXXX@files.yourcompany.com:/acme-inbox/2026/
```

A partner signs in with one of:

- **an SSH key** you paste into the key's Edit access panel (ECDSA or RSA; Ed25519 is not supported yet), with the access
  key id as user name. This is the safest: no secret travels at all.
- **the access key id and its secret** as user name and password.
- **a ScaleGuard OAuth client's id and secret** as user name and password, when that client is set for the partner.

What the listener allows and refuses:

- File transfer only: no shell, no commands other than `scp`, no port forwarding.
- Only current encryption (no CBC ciphers, no SHA-1, no small Diffie-Hellman groups). Very old clients can't connect.
- After 5 wrong passwords an address is refused for 15 minutes, and a connection gets 3 tries and 30 seconds to sign in.
- Every operation checks the partner's entry again: switching it off ends a session that is already open.
- Give partners the **host key** shown in the card, so they can compare it the first time they connect.

Good to know: a file is uploaded as a whole when the client closes it (up to 5 GB, `scaleguard.s3proxy.sftpMaxBytes`), so
resuming an upload and changing part of a file are refused, and the server needs free temporary disk space for uploads in
progress. Renaming works for files inside one share, not for folders. Dates and permissions shown are the bucket's own;
`chmod` and setting times do nothing. In a cluster behind one name, copy `sftp-hostkey.ser` from one node's data folder to
the others, or partners see a different host key per node.

## Activity

Every partner request, over S3, with a token or over SFTP and SCP, is in the access log like any other request, with the share and the key's id as its backend
(`s3:acme-inbox SGXXXXXXXXXXXXXXXXXX`). The page shows the latest 200, per partner; Analytics holds the rest for the
retention time. Rate limits and blocked IPs of the route apply before a request reaches the bucket.

## Good to know

- **Secrets** (the bucket's and the partners') are stored encrypted with a key made from the admin password. After a
  password change they can't be read: enter the bucket's secret again and issue new partner keys.
- **All data passes through this server**, so its bandwidth carries the transfers.
- **WAF**: uploads are files, not form input. If the firewall blocks legitimate uploads, switch it off for this route.
- **Signed chunks**: SDKs that sign every part of an upload (they do over plain HTTP) are refused; over HTTPS they don't.
- In a cluster the settings reach every node like other settings.

Admin API: [API.md](API.md#data-sharing-s3-proxy).
