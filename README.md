# Sentinel

Sentinel saves courier updates so support teams and tracking tools can see a shipment’s current status and event history.

## Start Sentinel

You need **JDK 21** and an internet connection for the first build. The terminal command downloads Maven if needed. Sentinel creates its own database under `data/`.

From the project folder, run the command for your system.

| System | Command |
| --- | --- |
| macOS or Linux | `./mvnw spring-boot:run` |
| Windows PowerShell | `.\mvnw.cmd spring-boot:run` |

Sentinel runs at [http://localhost:18080](http://localhost:18080). Request logs appear in the terminal running the app.

## Try the API

- **Bruno.** Open the [Bruno collection](collections/bruno) and select **Local**.
- **Postman.** Import the [Postman collection](collections/postman/Sentinel.postman_collection.json).

Run the requests in order. The first request creates fresh shipment IDs, so you can repeat the demo. The collections use `POST /shipment-events`, `GET /shipments/{shipmentId}`, and `GET /shipments/{shipmentId}/events`.

If you have the command-line tools installed, run `bru run --env Local` from `collections/bruno` or `newman run collections/postman/Sentinel.postman_collection.json` from the project folder.

## Run the simulator

With Sentinel running, open a second terminal in the project folder and run this with Python 3.

```sh
python3 scripts/simulate_traffic.py
```

On Windows, use `py -3` in place of `python3` if needed.

The simulator sends courier updates over time and makes separate status and history requests. It includes late updates and retries. Press **Ctrl+C** to stop, add `--verbose` to see every request, or add `--duration 60` for a one-minute run.

The simulator prints a summary every 10 seconds. Use `--help` to see all options, including how to change the traffic rates.

### Keep sample shipments separate

Sample shipments stay in the database. For a long run, start a separate copy of Sentinel from the project folder.

```sh
./mvnw spring-boot:run "-Dspring-boot.run.arguments=--server.port=18081 --spring.datasource.url=jdbc:h2:file:./data/simulator;DB_CLOSE_ON_EXIT=FALSE"
```

In PowerShell, replace `./mvnw` with `.\mvnw.cmd`. In a second terminal, point the simulator at that copy for a ten-minute run.

```sh
python3 scripts/simulate_traffic.py --url http://localhost:18081 --duration 600
```

## Run the tests

Run `python3 scripts/test_all.py` to run the API and simulator tests together. Use `./mvnw test` on macOS or Linux, or `.\mvnw.cmd test` in PowerShell, to run just the API tests.

See [NOTES.md](NOTES.md) for how Sentinel handles late, repeated, or invalid updates.
