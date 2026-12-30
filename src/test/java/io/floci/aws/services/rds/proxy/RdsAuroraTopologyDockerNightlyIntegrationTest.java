package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * The AWS drivers learn an Aurora PostgreSQL cluster's topology from {@code aurora_replica_status()} and the
 * member they reached from {@code aurora_db_instance_identifier()}; each endpoint answers as Aurora's would.
 */
@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RdsAuroraTopologyDockerNightlyIntegrationTest {

    private static final String MASTER_USER = "master";
    private static final String MASTER_PASSWORD = "Master123!";
    private static final String TOPOLOGY = "SELECT string_agg(server_id || ':' || session_id, ',' "
            + "ORDER BY session_id <> 'MASTER_SESSION_ID', server_id) || ' ' || aurora_db_instance_identifier() "
            + "FROM aurora_replica_status()";

    @BeforeEach
    void checkDocker() throws InterruptedException {
        assumeDocker();
    }

    @BeforeEach
    void registerPostgresDriver() throws ClassNotFoundException {
        Class.forName("org.postgresql.Driver");
    }

    @Test
    void clusterAndMemberEndpointsReportTheTopologyAndTheMemberReached() throws Exception {
        String clusterId = "aurora-topology-" + Long.toString(System.nanoTime(), 36);
        String writer = clusterId + "-1";
        String reader = clusterId + "-2";
        try {
            int clusterPort = rds("CreateDBCluster")
                    .formParam("DBClusterIdentifier", clusterId)
                    .formParam("Engine", "aurora-postgresql")
                    .formParam("MasterUsername", MASTER_USER)
                    .formParam("MasterUserPassword", MASTER_PASSWORD)
            .when().post("/").then().statusCode(200).extract().xmlPath()
                    .getInt("CreateDBClusterResponse.CreateDBClusterResult.DBCluster.Port");
            int writerPort = createMember(writer, clusterId);
            int readerPort = createMember(reader, clusterId);

            String members = writer + ":MASTER_SESSION_ID," + reader + ":" + reader;
            assertThat(topology(clusterPort), equalTo(members + " " + writer));
            assertThat(topology(writerPort), equalTo(members + " " + writer));
            assertThat(topology(readerPort), equalTo(members + " " + reader));
        } finally {
            for (String member : new String[] {reader, writer}) {
                rds("DeleteDBInstance")
                        .formParam("DBInstanceIdentifier", member)
                        .formParam("SkipFinalSnapshot", "true")
                .when().post("/");
            }
            rds("DeleteDBCluster")
                    .formParam("DBClusterIdentifier", clusterId)
                    .formParam("SkipFinalSnapshot", "true")
            .when().post("/");
        }
    }

    private static int createMember(String memberId, String clusterId) {
        return rds("CreateDBInstance")
                .formParam("DBInstanceIdentifier", memberId)
                .formParam("DBClusterIdentifier", clusterId)
                .formParam("DBInstanceClass", "db.r5.large")
                .formParam("Engine", "aurora-postgresql")
        .when().post("/").then().statusCode(200).extract().xmlPath()
                .getInt("CreateDBInstanceResponse.CreateDBInstanceResult.DBInstance.Endpoint.Port");
    }

    private static String topology(int port) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", MASTER_USER);
        properties.setProperty("password", MASTER_PASSWORD);
        properties.setProperty("sslmode", "disable");
        try (Connection connection = JdbcConnections.open(
                "jdbc:postgresql://127.0.0.1:" + port + "/postgres", properties);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(TOPOLOGY)) {
            rows.next();
            return rows.getString(1);
        }
    }
}
