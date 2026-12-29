# Data sharing (S3 proxy)

Give a partner S3 access to one folder of your bucket without giving them AWS credentials, a role in your account or even
the bucket's name. The partner gets an endpoint, a bucket name, an access key and a secret, all issued by ScaleGuard, and
uses them with any S3 tool:

```
aws s3 ls s3://acme-inbox/ --endpoint-url https://files.yourcompany.com
aws s3 cp report.csv s3://acme-inbox/2026/ --endpoint-url https://files.yourcompany.com
```

ScaleGuard checks the partner's signature, maps the request to the real bucket and folder, signs it again with the real
credentials and streams the answer back. Nothing happens until you add an address on the **Data sharing** page.

## Set up

1. **Address**: the host name partners use, for example `files.yourcompany.com`. It becomes a normal route (target scheme
   `s3`), so its certificate, rate limit and IP allow list are set on the route like for any other.
2. **Real bucket**: bucket, region, access key and secret (and an endpoint for R2, MinIO, Backblaze and other S3-compatible
   stores). Give this key only the rights partners should ever have, limited to the bucket.
3. **Share**: the bucket name partners see, and the folder of the real bucket behind it. **Test** lists one name with the
   saved credentials.
4. **Partner key**: one per partner, with the shares it may use and what it may do in each (read, write, list, delete),
   optionally with an end date. The secret is shown once.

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

## Activity

Every partner request is in the access log like any other request, with the share and the key's id as its backend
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
