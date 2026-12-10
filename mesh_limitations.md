## Technical Limitations and Potential Workarounds

### 1. Network Fragmentation
Problem: A traditional mesh requires a continuous path between devices for immediate delivery. Relays may disconnect, move away or run out of battery.
Potential solutions:
- Implement Delay-Tolerant Networking (DTN) and persistent store-and-forward.
- Allow moving devices to carry messages between disconnected network segments.
- Distribute messages through multiple independent paths.
Remaining limitation: Delivery cannot be guaranteed and delays may be unpredictable.

### 2. Android Background Execution
Problem: Android and manufacturer-specific battery management may terminate background relay processes.
Potential solutions:
- Use a foreground service with a persistent notification.
- Request appropriate Bluetooth and nearby-device permissions.
- Provide battery optimization configuration instructions where necessary.
- Persist messages locally and restore connections when the service resumes, where permitted.
Remaining limitation: Uninterrupted operation cannot be guaranteed across all devices or OS restrictions bypassed.

### 3. Battery Consumption
Problem: Continuous discovery, advertising and wireless connections may increase battery consumption.
Potential solutions:
- Implement adaptive discovery intervals and reduce scanning when no peers are detected.
- Batch transfers and avoid unnecessary active connections.
- Provide Eco, Balanced and Emergency power profiles.
- Reduce relay activity below configurable battery thresholds.
Remaining limitation: Consumption depends on hardware, radio activity, OS behavior and network density; physical testing is required.

### 4. Limited Communication Range
Problem: Bluetooth and local Wi-Fi have limited range, further reduced by walls, terrain and interference.
Potential solutions:
- Use multi-hop relaying and store-and-forward communication.
- Combine Bluetooth discovery with Wi-Fi transfers where supported.
- Introduce stationary relays in schools, public buildings, transport hubs and shelters.
- Consider optional LoRa hardware integration in future versions.
Remaining limitation: Software cannot overcome physical wireless range limits.

### 5. Low Adoption and Device Density
Problem: Insufficient participating devices can isolate users and communities.
Potential solutions:
- Provide everyday functionality to encourage installation before emergencies.
- Make passive relaying simple and explicitly opt-in.
- Minimize battery and storage requirements.
- Partner with schools, municipalities, event organizers and humanitarian organizations.
- Allow internet-connected devices to serve as optional gateways.
- Introduce dedicated relay nodes in low-density areas.
Remaining limitation: Coverage depends on adoption, geographical distribution and infrastructure.

### 6. Network Congestion and Broadcast Storms
Problem: Uncontrolled forwarding can repeatedly circulate messages and waste resources.
Potential solutions:
- Assign globally unique message IDs and maintain a database of seen IDs.
- Implement hop limits and expiration timestamps.
- Exchange message inventories and transfer only missing messages.
- Apply randomized transmission delays and rate limits.
- Prioritize emergency traffic.
Remaining limitation: Large-scale performance requires stress testing and simulation.

### 7. Message Delivery Reliability
Problem: Devices may disconnect during transmission.
Potential solutions:
- Implement acknowledgements and retries with exponential backoff.
- Store pending messages in persistent queues.
- Verify integrity using cryptographic hashes.
- Support resumable transfers for larger payloads.
- Distinguish relay acceptance from confirmed end-to-end delivery.
Remaining limitation: Delivery cannot be guaranteed without an available communication path.

### 8. Security and Privacy
Problem: Untrusted relays may inspect, modify, inject or drop messages.
Potential solutions:
- Implement end-to-end encryption for private messages and digital signatures for authenticity and integrity.
- Store private keys securely and minimize personal metadata.
- Encrypt sensitive local data.
- Forward encrypted payloads without exposing their contents to relays.
Remaining limitation: Encryption cannot prevent message dropping or all metadata observation. Secure identity verification and key distribution remain necessary.

### 9. Misinformation and Malicious Activity
Problem: Attackers may distribute false alerts, spam or misleading information.
Potential solutions:
- Use digitally signed announcements from trusted authorities.
- Distinguish verified announcements from community reports.
- Implement per-device rate limits, expiration timestamps, local blocking and filtering.
- Require verification before displaying official emergency alerts.
Remaining limitation: Signatures verify origin, not factual accuracy. Decentralized moderation remains challenging.

### 10. Hardware and Operating System Compatibility
Problem: Manufacturers, Android versions, chipsets and operating systems behave differently.
Potential solutions:
- Initially target Android and use established APIs such as Google Nearby Connections.
- Test across manufacturers and detect unsupported hardware or missing permissions.
- Provide fallback transports where feasible.
- Design the message protocol independently of the transport.
Remaining limitation: Nearby Connections requires compatible Google Play Services. Other platforms may require alternative implementations.

### 11. Storage Management
Problem: Relays may accumulate messages while disconnected.
Potential solutions:
- Implement automatic expiration and configurable storage limits.
- Prioritize emergency messages and remove expired or low-priority messages.
- Limit message sizes and large attachments.
- Maintain compact message inventories.
Remaining limitation: Storage and expiration policies may discard undelivered messages.

### 12. Initial Distribution Without Internet
Problem: Users without the application may be unable to join during an outage.
Potential solutions:
- Encourage adoption through everyday features.
- Support offline distribution through compatible Android file-sharing methods.
- Provide installation packages with verifiable signatures.
- Partner with institutions to distribute the application in advance.
Remaining limitation: Installation requires consent and may be restricted by device security settings.

## Proposed Architecture
- Mesh networking
- Delay-Tolerant Networking
- Store-and-forward communication
- Adaptive device discovery
- Message deduplication
- Priority-based propagation
- Energy-aware passive relaying
- Optional internet gateways

The system is designed to tolerate temporary disconnections, device movement and fragmented topology rather than requiring continuous connectivity.

## Proof-of-Concept Validation
| Test | Success criterion |
|---|---|
| Offline communication | Two devices exchange messages without internet |
| Multi-hop communication | A message reaches a device outside direct range |
| Network fragmentation | A message survives temporary disconnection |
| Store-and-forward | A moving relay transfers messages between isolated devices |
| Background operation | A locked device continues relaying |
| Deduplication | Repeated messages do not circulate indefinitely |
| Battery efficiency | Additional drain is measured against an idle baseline |
| Hardware compatibility | Communication works across Android manufacturers |
| Data persistence | Pending messages survive termination and restart |

## Project Scope
The initial prototype prioritizes reliable offline communication, multi-hop relaying, persistent storage and fragmentation tolerance. Advanced security, large-scale congestion management, cross-platform compatibility and long-term battery optimization are future development objectives. The system complements existing infrastructure rather than replacing emergency services or guaranteeing emergency delivery.

## Hackathon Priorities
| Priority | Feature | Reason |
|---|---|---|
| P0 | Device discovery | Fundamental dependency |
| P0 | Direct communication | Fundamental dependency |
| P0 | Multi-hop relaying | Core functionality |
| P0 | Deduplication | Prevents flooding |
| P0 | Store-and-forward | Main resilience feature |
| P1 | Background relaying | Real-world adoption |
| P1 | Automatic reconnection | Reliability |
| P1 | Adaptive scanning | Battery efficiency |
| P2 | Encryption | Production security |
| P2 | Internet gateways | Scalability |
| P2 | Trusted authority verification | Emergency use |

The main demonstration should prove recovery from network fragmentation without human intervention. These workarounds are proposed engineering strategies, not validated solutions. Background reliability, battery consumption and large-scale performance require physical testing.
