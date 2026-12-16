import * as path from 'node:path';
import * as cdk from 'aws-cdk-lib';
import { Construct } from 'constructs';
import * as apigw from 'aws-cdk-lib/aws-apigateway';
import * as budgets from 'aws-cdk-lib/aws-budgets';
import * as cognito from 'aws-cdk-lib/aws-cognito';
import * as dynamodb from 'aws-cdk-lib/aws-dynamodb';
import * as events from 'aws-cdk-lib/aws-events';
import * as targets from 'aws-cdk-lib/aws-events-targets';
import * as lambda from 'aws-cdk-lib/aws-lambda';
import * as sources from 'aws-cdk-lib/aws-lambda-event-sources';
import * as logs from 'aws-cdk-lib/aws-logs';
import * as s3 from 'aws-cdk-lib/aws-s3';
import * as sns from 'aws-cdk-lib/aws-sns';
import * as subs from 'aws-cdk-lib/aws-sns-subscriptions';
import * as sqs from 'aws-cdk-lib/aws-sqs';

export interface LedgerStackProps extends cdk.StackProps {
  /** Fat jar built by Maven (services/ledger-java/target/ledger.jar). */
  readonly ledgerJarPath: string;
  /** Receives risk alerts, reconciliation alerts and the monthly budget warning. */
  readonly alertEmail?: string;
  /** Monthly budget in USD that triggers a warning e-mail. */
  readonly monthlyBudgetUsd?: number;
}

/**
 * Everything is pay-per-use and removed by `cdk destroy`:
 * this is a portfolio stack, not a production one.
 */
export class LedgerStack extends cdk.Stack {
  constructor(scope: Construct, id: string, props: LedgerStackProps) {
    super(scope, id, props);
    const pythonCode = lambda.Code.fromAsset(path.join(__dirname, '../../services/risk-python/src'), {
      exclude: ['__pycache__', '*.pyc'],
    });

    // ---------- Data ----------
    const table = new dynamodb.Table(this, 'LedgerTable', {
      partitionKey: { name: 'PK', type: dynamodb.AttributeType.STRING },
      sortKey: { name: 'SK', type: dynamodb.AttributeType.STRING },
      billingMode: dynamodb.BillingMode.PAY_PER_REQUEST,
      stream: dynamodb.StreamViewType.NEW_IMAGE,
      timeToLiveAttribute: 'ttl',
      pointInTimeRecoverySpecification: { pointInTimeRecoveryEnabled: true },
      removalPolicy: cdk.RemovalPolicy.DESTROY,
    });

    const reportBucket = new s3.Bucket(this, 'ReportBucket', {
      blockPublicAccess: s3.BlockPublicAccess.BLOCK_ALL,
      encryption: s3.BucketEncryption.S3_MANAGED,
      enforceSSL: true,
      lifecycleRules: [{ expiration: cdk.Duration.days(90) }],
      removalPolicy: cdk.RemovalPolicy.DESTROY,
      autoDeleteObjects: true,
    });

    const alerts = new sns.Topic(this, 'AlertTopic', { displayName: 'pix-ledger alerts' });
    if (props.alertEmail) {
      alerts.addSubscription(new subs.EmailSubscription(props.alertEmail));
    }

    // ---------- Auth ----------
    const userPool = new cognito.UserPool(this, 'Users', {
      selfSignUpEnabled: false,
      signInAliases: { email: true },
      autoVerify: { email: true },
      passwordPolicy: { minLength: 10, requireSymbols: false },
      accountRecovery: cognito.AccountRecovery.EMAIL_ONLY,
      removalPolicy: cdk.RemovalPolicy.DESTROY,
    });
    const userPoolClient = userPool.addClient('CliClient', {
      authFlows: { userPassword: true, userSrp: true },
      accessTokenValidity: cdk.Duration.hours(1),
      idTokenValidity: cdk.Duration.hours(1),
    });

    // ---------- Java ledger core (SnapStart) ----------
    const ledgerFn = new lambda.Function(this, 'LedgerApiFn', {
      runtime: lambda.Runtime.JAVA_21,
      architecture: lambda.Architecture.X86_64,
      code: lambda.Code.fromAsset(props.ledgerJarPath),
      handler: 'io.pixledger.api.ApiHandler::handleRequest',
      memorySize: 1024,
      timeout: cdk.Duration.seconds(15),
      snapStart: lambda.SnapStartConf.ON_PUBLISHED_VERSIONS,
      tracing: lambda.Tracing.ACTIVE,
      environment: {
        TABLE_NAME: table.tableName,
        JAVA_TOOL_OPTIONS: '-XX:+TieredCompilation -XX:TieredStopAtLevel=1',
      },
      logGroup: this.logGroup('LedgerApiLogs'),
    });
    table.grantReadWriteData(ledgerFn);
    cdk.Annotations.of(ledgerFn).acknowledgeWarning(
      '@aws-cdk/aws-lambda:snapStartRequirePublish', 'Invoked only through the published "live" alias below');
    // SnapStart only applies to published versions, so API Gateway must call an alias, not $LATEST.
    const ledgerLive = new lambda.Alias(this, 'LedgerApiLive', {
      aliasName: 'live',
      version: ledgerFn.currentVersion,
    });

    // ---------- Python risk scoring (DynamoDB Streams) ----------
    const riskFn = new lambda.Function(this, 'RiskFn', {
      runtime: lambda.Runtime.PYTHON_3_13,
      code: pythonCode,
      handler: 'risk_handler.handler',
      memorySize: 256,
      timeout: cdk.Duration.seconds(30),
      tracing: lambda.Tracing.ACTIVE,
      environment: { TABLE_NAME: table.tableName, ALERT_TOPIC_ARN: alerts.topicArn },
      logGroup: this.logGroup('RiskLogs'),
    });
    table.grantReadWriteData(riskFn);
    alerts.grantPublish(riskFn);

    const riskDlq = new sqs.Queue(this, 'RiskDlq', { retentionPeriod: cdk.Duration.days(14) });
    riskFn.addEventSource(new sources.DynamoEventSource(table, {
      startingPosition: lambda.StartingPosition.TRIM_HORIZON,
      batchSize: 10,
      retryAttempts: 3,
      bisectBatchOnError: true,
      reportBatchItemFailures: true,
      onFailure: new sources.SqsDlq(riskDlq),
      // Only new transfers reach the function: no invocations (and no cost) for other writes.
      filters: [lambda.FilterCriteria.filter({
        eventName: lambda.FilterRule.isEqual('INSERT'),
        dynamodb: { NewImage: { entityType: { S: lambda.FilterRule.isEqual('TRANSFER') } } },
      })],
    }));

    // ---------- Python daily reconciliation ----------
    const reconciliationFn = new lambda.Function(this, 'ReconciliationFn', {
      runtime: lambda.Runtime.PYTHON_3_13,
      code: pythonCode,
      handler: 'reconciliation_handler.handler',
      memorySize: 512,
      timeout: cdk.Duration.minutes(5),
      tracing: lambda.Tracing.ACTIVE,
      environment: {
        TABLE_NAME: table.tableName,
        REPORT_BUCKET: reportBucket.bucketName,
        ALERT_TOPIC_ARN: alerts.topicArn,
      },
      logGroup: this.logGroup('ReconciliationLogs'),
    });
    table.grantReadData(reconciliationFn);
    reportBucket.grantPut(reconciliationFn);
    alerts.grantPublish(reconciliationFn);
    new events.Rule(this, 'DailyReconciliation', {
      // 06:00 UTC = 03:00 in Sao Paulo
      schedule: events.Schedule.cron({ minute: '0', hour: '6' }),
      targets: [new targets.LambdaFunction(reconciliationFn)],
    });

    // ---------- API (TypeScript-defined contract) ----------
    const api = new apigw.RestApi(this, 'LedgerApi', {
      restApiName: 'pix-ledger',
      description: 'Pix-style instant transfer ledger',
      deployOptions: {
        stageName: 'v1',
        // Low limits on purpose: protects the AWS bill if the URL leaks.
        throttlingRateLimit: 10,
        throttlingBurstLimit: 20,
        tracingEnabled: true,
      },
      defaultMethodOptions: {
        authorizationType: apigw.AuthorizationType.COGNITO,
        authorizer: new apigw.CognitoUserPoolsAuthorizer(this, 'Authorizer', { cognitoUserPools: [userPool] }),
      },
    });

    // Bad requests are rejected by API Gateway before they cost a Lambda invocation.
    const bodyValidator = api.addRequestValidator('BodyValidator', { validateRequestBody: true });
    const transferValidator = api.addRequestValidator('TransferValidator', {
      validateRequestBody: true,
      validateRequestParameters: true,
    });
    const amount: apigw.JsonSchema = { type: apigw.JsonSchemaType.STRING, pattern: '^[0-9]{1,7}(\\.[0-9]{1,2})?$' };
    const depositModel = api.addModel('DepositModel', {
      contentType: 'application/json',
      schema: {
        type: apigw.JsonSchemaType.OBJECT,
        required: ['amount'],
        additionalProperties: false,
        properties: { amount },
      },
    });
    const transferModel = api.addModel('TransferModel', {
      contentType: 'application/json',
      schema: {
        type: apigw.JsonSchemaType.OBJECT,
        required: ['fromAccountId', 'toAccountId', 'amount'],
        additionalProperties: false,
        properties: {
          fromAccountId: { type: apigw.JsonSchemaType.STRING, minLength: 1, maxLength: 64 },
          toAccountId: { type: apigw.JsonSchemaType.STRING, minLength: 1, maxLength: 64 },
          amount,
          description: { type: apigw.JsonSchemaType.STRING, maxLength: 140 },
        },
      },
    });

    const integration = new apigw.LambdaIntegration(ledgerLive);
    const accountsResource = api.root.addResource('accounts');
    accountsResource.addMethod('POST', integration);
    const account = accountsResource.addResource('{accountId}');
    account.addMethod('GET', integration);
    account.addResource('deposits').addMethod('POST', integration, {
      requestValidator: bodyValidator,
      requestModels: { 'application/json': depositModel },
    });
    account.addResource('statement').addMethod('GET', integration);
    api.root.addResource('transfers').addMethod('POST', integration, {
      requestValidator: transferValidator,
      requestModels: { 'application/json': transferModel },
      requestParameters: { 'method.request.header.Idempotency-Key': true },
    });

    // ---------- Cost guard ----------
    if (props.alertEmail) {
      new budgets.CfnBudget(this, 'MonthlyBudget', {
        budget: {
          budgetType: 'COST',
          timeUnit: 'MONTHLY',
          budgetLimit: { amount: props.monthlyBudgetUsd ?? 5, unit: 'USD' },
        },
        notificationsWithSubscribers: [{
          notification: { notificationType: 'ACTUAL', comparisonOperator: 'GREATER_THAN', threshold: 80 },
          subscribers: [{ subscriptionType: 'EMAIL', address: props.alertEmail }],
        }],
      });
    }

    new cdk.CfnOutput(this, 'ApiUrl', { value: api.url });
    new cdk.CfnOutput(this, 'UserPoolId', { value: userPool.userPoolId });
    new cdk.CfnOutput(this, 'UserPoolClientId', { value: userPoolClient.userPoolClientId });
    new cdk.CfnOutput(this, 'TableName', { value: table.tableName });
    new cdk.CfnOutput(this, 'ReportBucketName', { value: reportBucket.bucketName });
  }

  private logGroup(id: string): logs.LogGroup {
    return new logs.LogGroup(this, id, {
      retention: logs.RetentionDays.ONE_WEEK,
      removalPolicy: cdk.RemovalPolicy.DESTROY,
    });
  }
}
